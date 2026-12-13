package com.example.scheduler.core.netty;

import com.example.scheduler.common.constant.RedisKeys;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.util.JacksonUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

@Component
public class NettyResultServer {

    public static final int MAX_FRAME_LENGTH = 65_536;
    private static final Logger log = LoggerFactory.getLogger(NettyResultServer.class);

    private final String host;
    private final int configuredPort;
    private final SimpMessagingTemplate messagingTemplate;
    private final StringRedisTemplate redisTemplate;
    private final Counter receivedCounter;
    private final AtomicLong receivedFrames = new AtomicLong(0);
    private final AtomicLong heartbeatFrames = new AtomicLong(0);

    private volatile Consumer<CallbackFrame> frameListener;
    private volatile int boundPort = -1;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ChannelFuture bindFuture;

    public NettyResultServer(SimpMessagingTemplate messagingTemplate, String host, int configuredPort) {
        this(messagingTemplate, null, null, host, configuredPort);
    }

    @Autowired
    public NettyResultServer(
            SimpMessagingTemplate messagingTemplate,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${scheduler.callback.host:0.0.0.0}") String host,
            @Value("${scheduler.callback.port:19090}") int configuredPort) {
        this.messagingTemplate = messagingTemplate;
        this.redisTemplate = redisTemplate;
        this.receivedCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.callback.frames.total");
        this.host = host;
        this.configuredPort = configuredPort;
    }

    public void setFrameListener(Consumer<CallbackFrame> frameListener) {
        this.frameListener = frameListener;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public long getReceivedFrames() {
        return receivedFrames.get();
    }

    public long getHeartbeatFrames() {
        return heartbeatFrames.get();
    }

    @PostConstruct
    public void start() {
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 256)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast("idle", new IdleStateHandler(90, 0, 0, TimeUnit.SECONDS))
                                    .addLast("frameDecoder", new LengthFieldBasedFrameDecoder(MAX_FRAME_LENGTH, 0, 4, 0, 4))
                                    .addLast("frameEncoder", new LengthFieldPrepender(4))
                                    .addLast("stringDecoder", new StringDecoder(StandardCharsets.UTF_8))
                                    .addLast("stringEncoder", new StringEncoder(StandardCharsets.UTF_8))
                                    .addLast("serverHandler", new ServerFrameHandler());
                        }
                    });

            bindFuture = bootstrap.bind(host, configuredPort).sync();
            InetSocketAddress localAddress = (InetSocketAddress) bindFuture.channel().localAddress();
            boundPort = localAddress.getPort();
            log.info("Netty callback server started on {}:{}", host, boundPort);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Start netty callback server interrupted", ex);
        } catch (Exception ex) {
            shutdown();
            throw new IllegalStateException("Start netty callback server failed", ex);
        }
    }

    @PreDestroy
    public void stop() {
        shutdown();
    }

    private void shutdown() {
        if (bindFuture != null && bindFuture.channel() != null) {
            bindFuture.channel().close().syncUninterruptibly();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(100, 1000, TimeUnit.MILLISECONDS);
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(100, 1000, TimeUnit.MILLISECONDS);
        }
    }

    private final class ServerFrameHandler extends SimpleChannelInboundHandler<String> {

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, String payload) {
            if (payload == null || payload.isBlank()) {
                return;
            }
            CallbackFrame frame;
            try {
                frame = JacksonUtil.fromJson(payload, CallbackFrame.class);
            } catch (Exception ex) {
                log.warn("Malformed callback frame dropped: {}", payload, ex);
                return;
            }

            if (frame.getFrameType() == CallbackFrame.FrameType.HEARTBEAT) {
                heartbeatFrames.incrementAndGet();
                log.debug("Received Netty heartbeat from worker={}", frame.getWorkerId());
                return;
            }

            receivedFrames.incrementAndGet();
            if (receivedCounter != null) {
                receivedCounter.increment();
            }
            Consumer<CallbackFrame> listener = frameListener;
            if (listener != null) {
                listener.accept(frame);
            }
            publishToWebSocketCluster(payload);
        }

        private void publishToWebSocketCluster(String payload) {
            if (redisTemplate != null) {
                try {
                    redisTemplate.convertAndSend(RedisKeys.WS_BROADCAST_CHANNEL, payload);
                    return;
                } catch (Exception ex) {
                    log.warn("Redis Pub/Sub broadcast failed, falling back to local WebSocket push", ex);
                }
            }
            if (messagingTemplate != null) {
                messagingTemplate.convertAndSend("/topic/job-result", payload);
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.READER_IDLE) {
                log.info("Closing idle worker callback channel: {}", ctx.channel().remoteAddress());
                ctx.close();
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.warn("Netty callback connection error", cause);
            ctx.close();
        }
    }
}
