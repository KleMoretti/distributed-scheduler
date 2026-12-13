package com.example.scheduler.worker.netty;

import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.util.JacksonUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class NettyResultClient {

    public static final int MAX_FRAME_LENGTH = 65_536;
    private static final Logger log = LoggerFactory.getLogger(NettyResultClient.class);

    private final List<InetSocketAddress> endpoints;
    private final String workerId;
    private final int lowWaterMarkBytes;
    private final int highWaterMarkBytes;
    private final long initialReconnectDelayMs;
    private final long maxReconnectDelayMs;

    private final ArrayBlockingQueue<CallbackFrame> pendingQueue;
    private final AtomicReference<Channel> channelRef = new AtomicReference<>();
    private final AtomicReference<InetSocketAddress> activeEndpointRef = new AtomicReference<>();
    private final AtomicInteger endpointCursor = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempt = new AtomicInteger(0);

    private final AtomicLong sentCount = new AtomicLong(0);
    private final AtomicLong droppedNonFinalCount = new AtomicLong(0);
    private final AtomicLong droppedFinalCount = new AtomicLong(0);
    private final AtomicLong reconnectCount = new AtomicLong(0);

    private final Counter droppedNonFinalCounter;
    private final Counter droppedFinalCounter;

    private EventLoopGroup group;
    private Bootstrap bootstrap;

    @Autowired
    public NettyResultClient(
            @Value("${scheduler.callback.endpoints:}") String endpointsSpec,
            @Value("${scheduler.callback.host:127.0.0.1}") String host,
            @Value("${scheduler.callback.port:19090}") int port,
            @Value("${scheduler.worker.id:worker-1}") String workerId,
            @Value("${scheduler.callback.low-water-mark-bytes:8388608}") int lowWaterMarkBytes,
            @Value("${scheduler.callback.high-water-mark-bytes:33554432}") int highWaterMarkBytes,
            @Value("${scheduler.callback.buffer-capacity:4096}") int bufferCapacity,
            @Autowired(required = false) MeterRegistry meterRegistry) {
        this(parseEndpoints(endpointsSpec, host, port), workerId, lowWaterMarkBytes, highWaterMarkBytes,
                bufferCapacity, 1_000L, 30_000L, meterRegistry);
    }

    public NettyResultClient(String host,
                             int port,
                             String workerId,
                             int lowWaterMarkBytes,
                             int highWaterMarkBytes,
                             int bufferCapacity,
                             long initialReconnectDelayMs,
                             long maxReconnectDelayMs) {
        this(List.of(InetSocketAddress.createUnresolved(host, port)), workerId, lowWaterMarkBytes,
                highWaterMarkBytes, bufferCapacity, initialReconnectDelayMs, maxReconnectDelayMs, null);
    }

    public NettyResultClient(List<InetSocketAddress> endpoints,
                             String workerId,
                             int lowWaterMarkBytes,
                             int highWaterMarkBytes,
                             int bufferCapacity,
                             long initialReconnectDelayMs,
                             long maxReconnectDelayMs) {
        this(endpoints, workerId, lowWaterMarkBytes, highWaterMarkBytes, bufferCapacity,
                initialReconnectDelayMs, maxReconnectDelayMs, null);
    }

    public NettyResultClient(List<InetSocketAddress> endpoints,
                             String workerId,
                             int lowWaterMarkBytes,
                             int highWaterMarkBytes,
                             int bufferCapacity,
                             long initialReconnectDelayMs,
                             long maxReconnectDelayMs,
                             MeterRegistry meterRegistry) {
        if (endpoints == null || endpoints.isEmpty()) {
            throw new IllegalArgumentException("At least one callback endpoint must be configured");
        }
        this.endpoints = List.copyOf(endpoints);
        this.workerId = workerId;
        this.lowWaterMarkBytes = Math.max(1024, lowWaterMarkBytes);
        this.highWaterMarkBytes = Math.max(this.lowWaterMarkBytes * 2, highWaterMarkBytes);
        this.pendingQueue = new ArrayBlockingQueue<>(Math.max(16, bufferCapacity));
        this.initialReconnectDelayMs = Math.max(50L, initialReconnectDelayMs);
        this.maxReconnectDelayMs = Math.max(this.initialReconnectDelayMs, maxReconnectDelayMs);

        if (meterRegistry != null) {
            Gauge.builder("scheduler.netty.buffered", pendingQueue, ArrayBlockingQueue::size)
                    .tag("worker", workerId)
                    .register(meterRegistry);
            this.droppedNonFinalCounter = meterRegistry.counter("scheduler.netty.dropped.non_final.total", "worker", workerId);
            this.droppedFinalCounter = meterRegistry.counter("scheduler.netty.dropped.final.total", "worker", workerId);
        } else {
            this.droppedNonFinalCounter = null;
            this.droppedFinalCounter = null;
        }
    }

    public static List<InetSocketAddress> parseEndpoints(String endpointsSpec, String fallbackHost, int fallbackPort) {
        if (endpointsSpec == null || endpointsSpec.isBlank()) {
            return List.of(InetSocketAddress.createUnresolved(fallbackHost, fallbackPort));
        }
        List<InetSocketAddress> result = new ArrayList<>();
        for (String raw : endpointsSpec.split(",")) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int colon = trimmed.lastIndexOf(':');
            if (colon <= 0 || colon == trimmed.length() - 1) {
                throw new IllegalArgumentException("Invalid callback endpoint (expected host:port): " + trimmed);
            }
            String h = trimmed.substring(0, colon).trim();
            int p = Integer.parseInt(trimmed.substring(colon + 1).trim());
            result.add(InetSocketAddress.createUnresolved(h, p));
        }
        if (result.isEmpty()) {
            return List.of(InetSocketAddress.createUnresolved(fallbackHost, fallbackPort));
        }
        return Collections.unmodifiableList(result);
    }

    @PostConstruct
    public void init() {
        closed.set(false);
        group = new NioEventLoopGroup(1);
        bootstrap = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2_000)
                .option(ChannelOption.WRITE_BUFFER_WATER_MARK,
                        new WriteBufferWaterMark(lowWaterMarkBytes, highWaterMarkBytes))
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("idle", new IdleStateHandler(0, 30, 0, TimeUnit.SECONDS))
                                .addLast("frameDecoder", new LengthFieldBasedFrameDecoder(MAX_FRAME_LENGTH, 0, 4, 0, 4))
                                .addLast("frameEncoder", new LengthFieldPrepender(4))
                                .addLast("stringDecoder", new StringDecoder(StandardCharsets.UTF_8))
                                .addLast("stringEncoder", new StringEncoder(StandardCharsets.UTF_8))
                                .addLast("clientHandler", new ClientChannelHandler());
                    }
                });
        connectAsync();
    }

    @PreDestroy
    public void destroy() {
        closed.set(true);
        Channel ch = channelRef.getAndSet(null);
        if (ch != null) {
            ch.close();
        }
        if (group != null) {
            group.shutdownGracefully(100, 1000, TimeUnit.MILLISECONDS);
        }
    }

    public boolean isConnected() {
        Channel ch = channelRef.get();
        return ch != null && ch.isActive();
    }

    public InetSocketAddress getActiveEndpoint() {
        return activeEndpointRef.get();
    }

    public List<InetSocketAddress> getEndpoints() {
        return endpoints;
    }

    public void sendFrame(CallbackFrame frame) {
        if (frame == null || closed.get()) {
            return;
        }
        enqueueWithBackpressure(frame);

        Channel ch = channelRef.get();
        if (ch != null && ch.isActive()) {
            if (ch.isWritable()) {
                ch.eventLoop().execute(() -> drainQueue(ch));
            }
        } else {
            connectAsync();
        }
    }

    private void enqueueWithBackpressure(CallbackFrame frame) {
        if (pendingQueue.offer(frame)) {
            return;
        }
        if (frame.getFrameType() != CallbackFrame.FrameType.FINAL) {
            droppedNonFinalCount.incrementAndGet();
            if (droppedNonFinalCounter != null) {
                droppedNonFinalCounter.increment();
            }
            return;
        }

        synchronized (pendingQueue) {
            if (pendingQueue.offer(frame)) {
                return;
            }
            Iterator<CallbackFrame> it = pendingQueue.iterator();
            while (it.hasNext()) {
                CallbackFrame queued = it.next();
                if (queued.getFrameType() != CallbackFrame.FrameType.FINAL) {
                    it.remove();
                    droppedNonFinalCount.incrementAndGet();
                    if (droppedNonFinalCounter != null) {
                        droppedNonFinalCounter.increment();
                    }
                    if (pendingQueue.offer(frame)) {
                        return;
                    }
                }
            }
        }
        droppedFinalCount.incrementAndGet();
        if (droppedFinalCounter != null) {
            droppedFinalCounter.increment();
        }
        log.warn("Callback buffer saturated with FINAL frames; dropping frame logId={} (DB job_log retains truth)",
                frame.getLogId());
    }

    private void drainQueue(Channel ch) {
        if (ch == null || !ch.isActive()) {
            return;
        }
        int flushed = 0;
        while (ch.isActive() && ch.isWritable()) {
            CallbackFrame frame = pendingQueue.poll();
            if (frame == null) {
                break;
            }
            String json = JacksonUtil.toJson(frame);
            ch.write(json);
            sentCount.incrementAndGet();
            flushed++;
            if (flushed >= 64) {
                ch.flush();
                flushed = 0;
            }
        }
        if (flushed > 0) {
            ch.flush();
        }
    }

    private InetSocketAddress nextEndpoint() {
        int idx = Math.floorMod(endpointCursor.getAndIncrement(), endpoints.size());
        return endpoints.get(idx);
    }

    private void connectAsync() {
        if (closed.get() || bootstrap == null) {
            return;
        }
        Channel current = channelRef.get();
        if (current != null && current.isActive()) {
            return;
        }
        if (!connecting.compareAndSet(false, true)) {
            return;
        }

        InetSocketAddress target = nextEndpoint();
        bootstrap.connect(target.getHostString(), target.getPort()).addListener((ChannelFuture future) -> {
            connecting.set(false);
            if (closed.get()) {
                if (future.isSuccess()) {
                    future.channel().close();
                }
                return;
            }
            if (future.isSuccess()) {
                Channel ch = future.channel();
                channelRef.set(ch);
                activeEndpointRef.set(target);
                int previousAttempts = reconnectAttempt.getAndSet(0);
                if (previousAttempts > 0) {
                    reconnectCount.incrementAndGet();
                }
                log.info("Connected Netty callback channel to {}:{}", target.getHostString(), target.getPort());
                ch.eventLoop().execute(() -> drainQueue(ch));
            } else {
                log.debug("Failed connecting Netty callback channel to {}:{}", target.getHostString(), target.getPort());
                scheduleReconnect();
            }
        });
    }

    private void scheduleReconnect() {
        if (closed.get() || group == null || group.isShuttingDown()) {
            return;
        }
        int attempt = reconnectAttempt.incrementAndGet();
        // When multiple endpoints exist, fail over rapidly on the first attempt before exponential backoff
        long delayMs;
        if (endpoints.size() > 1 && attempt == 1) {
            delayMs = initialReconnectDelayMs;
        } else {
            long shift = Math.min(attempt - 1, 10);
            delayMs = Math.min(maxReconnectDelayMs, initialReconnectDelayMs * (1L << shift));
        }
        log.debug("Netty callback reconnect scheduled in {}ms (attempt={}, endpoints={})",
                delayMs, attempt, endpoints.size());
        group.schedule(this::connectAsync, delayMs, TimeUnit.MILLISECONDS);
    }

    public long getSentCount() {
        return sentCount.get();
    }

    public long getDroppedNonFinalCount() {
        return droppedNonFinalCount.get();
    }

    public long getDroppedFinalCount() {
        return droppedFinalCount.get();
    }

    public long getReconnectCount() {
        return reconnectCount.get();
    }

    public int getBufferedCount() {
        return pendingQueue.size();
    }

    private final class ClientChannelHandler extends ChannelInboundHandlerAdapter {

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            channelRef.set(ctx.channel());
            drainQueue(ctx.channel());
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            if (ctx.channel().isWritable()) {
                drainQueue(ctx.channel());
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.WRITER_IDLE) {
                if (ctx.channel().isWritable()) {
                    ctx.writeAndFlush(JacksonUtil.toJson(CallbackFrame.heartbeat(workerId)));
                }
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            channelRef.compareAndSet(ctx.channel(), null);
            InetSocketAddress prev = activeEndpointRef.getAndSet(null);
            if (!closed.get()) {
                log.warn("Netty callback channel disconnected from {}, scheduling failover reconnect",
                        prev == null ? endpoints : prev.getHostString() + ":" + prev.getPort());
                scheduleReconnect();
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warn("Netty callback client channel error", cause);
            ctx.close();
        }
    }
}
