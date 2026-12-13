package com.example.scheduler.worker.netty;

import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.util.JacksonUtil;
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

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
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

    private final String host;
    private final int port;
    private final String workerId;
    private final int lowWaterMarkBytes;
    private final int highWaterMarkBytes;
    private final long initialReconnectDelayMs;
    private final long maxReconnectDelayMs;

    private final ArrayBlockingQueue<CallbackFrame> pendingQueue;
    private final AtomicReference<Channel> channelRef = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempt = new AtomicInteger(0);

    private final AtomicLong sentCount = new AtomicLong(0);
    private final AtomicLong droppedNonFinalCount = new AtomicLong(0);
    private final AtomicLong droppedFinalCount = new AtomicLong(0);
    private final AtomicLong reconnectCount = new AtomicLong(0);

    private EventLoopGroup group;
    private Bootstrap bootstrap;

    @Autowired
    public NettyResultClient(
            @Value("${scheduler.callback.host:127.0.0.1}") String host,
            @Value("${scheduler.callback.port:19090}") int port,
            @Value("${scheduler.worker.id:worker-1}") String workerId,
            @Value("${scheduler.callback.low-water-mark-bytes:8388608}") int lowWaterMarkBytes,
            @Value("${scheduler.callback.high-water-mark-bytes:33554432}") int highWaterMarkBytes,
            @Value("${scheduler.callback.buffer-capacity:4096}") int bufferCapacity) {
        this(host, port, workerId, lowWaterMarkBytes, highWaterMarkBytes, bufferCapacity, 1_000L, 30_000L);
    }

    public NettyResultClient(String host,
                             int port,
                             String workerId,
                             int lowWaterMarkBytes,
                             int highWaterMarkBytes,
                             int bufferCapacity,
                             long initialReconnectDelayMs,
                             long maxReconnectDelayMs) {
        this.host = host;
        this.port = port;
        this.workerId = workerId;
        this.lowWaterMarkBytes = Math.max(1024, lowWaterMarkBytes);
        this.highWaterMarkBytes = Math.max(this.lowWaterMarkBytes * 2, highWaterMarkBytes);
        this.pendingQueue = new ArrayBlockingQueue<>(Math.max(16, bufferCapacity));
        this.initialReconnectDelayMs = Math.max(50L, initialReconnectDelayMs);
        this.maxReconnectDelayMs = Math.max(this.initialReconnectDelayMs, maxReconnectDelayMs);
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
        // Bounded buffer full -> tiered degradation: drop non-FINAL frames first, preserve FINAL frames
        if (frame.getFrameType() != CallbackFrame.FrameType.FINAL) {
            droppedNonFinalCount.incrementAndGet();
            return;
        }

        // Evict one queued non-FINAL frame to make room for FINAL frame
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
                    if (pendingQueue.offer(frame)) {
                        return;
                    }
                }
            }
        }
        droppedFinalCount.incrementAndGet();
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

        bootstrap.connect(host, port).addListener((ChannelFuture future) -> {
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
                int previousAttempts = reconnectAttempt.getAndSet(0);
                if (previousAttempts > 0) {
                    reconnectCount.incrementAndGet();
                }
                log.info("Connected Netty callback channel to {}:{}", host, port);
                ch.eventLoop().execute(() -> drainQueue(ch));
            } else {
                scheduleReconnect();
            }
        });
    }

    private void scheduleReconnect() {
        if (closed.get() || group == null || group.isShuttingDown()) {
            return;
        }
        int attempt = reconnectAttempt.incrementAndGet();
        long shift = Math.min(attempt - 1, 10);
        long delayMs = Math.min(maxReconnectDelayMs, initialReconnectDelayMs * (1L << shift));
        log.debug("Netty callback reconnect scheduled in {}ms (attempt={})", delayMs, attempt);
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
            if (!closed.get()) {
                log.warn("Netty callback channel disconnected from {}:{}, scheduling reconnect", host, port);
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
