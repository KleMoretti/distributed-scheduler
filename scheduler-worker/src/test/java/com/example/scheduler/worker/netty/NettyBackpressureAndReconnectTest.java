package com.example.scheduler.worker.netty;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.util.JacksonUtil;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class NettyBackpressureAndReconnectTest {

    private static final class TestCallbackServer implements AutoCloseable {
        private final EventLoopGroup boss = new NioEventLoopGroup(1);
        private final EventLoopGroup worker = new NioEventLoopGroup(2);
        private final Channel serverChannel;
        private final int port;

        TestCallbackServer(int port, Consumer<CallbackFrame> onFrame, AtomicInteger decodeErrors) throws InterruptedException {
            ServerBootstrap b = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(new LengthFieldBasedFrameDecoder(NettyResultClient.MAX_FRAME_LENGTH, 0, 4, 0, 4))
                                    .addLast(new LengthFieldPrepender(4))
                                    .addLast(new StringDecoder(StandardCharsets.UTF_8))
                                    .addLast(new StringEncoder(StandardCharsets.UTF_8))
                                    .addLast(new SimpleChannelInboundHandler<String>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, String msg) {
                                            try {
                                                onFrame.accept(JacksonUtil.fromJson(msg, CallbackFrame.class));
                                            } catch (Exception ex) {
                                                decodeErrors.incrementAndGet();
                                            }
                                        }
                                    });
                        }
                    });
            this.serverChannel = b.bind("127.0.0.1", port).sync().channel();
            this.port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
        }

        int port() {
            return port;
        }

        @Override
        public void close() {
            serverChannel.close().syncUninterruptibly();
            worker.shutdownGracefully(50, 500, java.util.concurrent.TimeUnit.MILLISECONDS).syncUninterruptibly();
            boss.shutdownGracefully(50, 500, java.util.concurrent.TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    void burst10000FramesWithSpecialCharsHasZeroStickyPacketOrDecodeErrors() throws Exception {
        int total = 10_000;
        AtomicInteger received = new AtomicInteger(0);
        AtomicInteger decodeErrors = new AtomicInteger(0);
        AtomicInteger payloadMatches = new AtomicInteger(0);

        try (TestCallbackServer server = new TestCallbackServer(0, frame -> {
            received.incrementAndGet();
            if (frame.getMessage() != null && frame.getMessage().contains("line1\nline2,comma,\"quote\",中文")) {
                payloadMatches.incrementAndGet();
            }
        }, decodeErrors)) {
            NettyResultClient client = new NettyResultClient(
                    "127.0.0.1", server.port(), "worker-burst",
                    1024 * 64, 1024 * 256, 16_384, 100, 1000);
            client.init();
            try {
                Awaitility.await().atMost(Duration.ofSeconds(5)).until(client::isConnected);

                long now = System.currentTimeMillis();
                for (int i = 0; i < total; i++) {
                    client.sendFrame(CallbackFrame.finalResult(
                            (long) i, 1L, "worker-burst", JobLogStatus.SUCCESS, 0, i % 4, 4,
                            now, now + 10, "idx=" + i + ",line1\nline2,comma,\"quote\",中文"));
                }

                Awaitility.await().atMost(Duration.ofSeconds(15))
                        .untilAsserted(() -> assertThat(received.get()).isEqualTo(total));

                assertThat(decodeErrors.get()).isZero();
                assertThat(payloadMatches.get()).isEqualTo(total);
                assertThat(client.getDroppedFinalCount()).isZero();
                assertThat(client.getBufferedCount()).isZero();
            } finally {
                client.destroy();
            }
        }
    }

    @Test
    void backpressureDropsNonFinalFramesPreservesFinalFramesAndFlushesOnReconnect() throws Exception {
        AtomicInteger decodeErrors = new AtomicInteger(0);
        Set<Long> receivedFinalLogIds = ConcurrentHashMap.newKeySet();

        TestCallbackServer server1 = new TestCallbackServer(0, frame -> {
            if (frame.getFrameType() == CallbackFrame.FrameType.FINAL) {
                receivedFinalLogIds.add(frame.getLogId());
            }
        }, decodeErrors);
        int port = server1.port();

        NettyResultClient client = new NettyResultClient(
                "127.0.0.1", port, "worker-bp",
                4096, 8192, 32, 100, 500);
        client.init();
        try {
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(client::isConnected);

            // Simulate server crash / network disconnect
            server1.close();
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !client.isConnected());

            // Flood bounded buffer (cap=32) with 40 PROGRESS frames + 10 FINAL frames while disconnected
            long now = System.currentTimeMillis();
            for (int i = 0; i < 40; i++) {
                client.sendFrame(CallbackFrame.progress(
                        1000L + i, 1L, "worker-bp", JobLogStatus.RUNNING, 0, 0, 1, now, "progress-" + i));
            }
            for (int i = 1; i <= 10; i++) {
                client.sendFrame(CallbackFrame.finalResult(
                        (long) i, 1L, "worker-bp", JobLogStatus.SUCCESS, 0, 0, 1, now, now + 5, "done-" + i));
            }

            assertThat(client.getDroppedNonFinalCount()).isGreaterThan(0);
            assertThat(client.getDroppedFinalCount()).isZero();

            // Restart server on the same port -> client must auto-reconnect and flush all 10 FINAL frames
            try (TestCallbackServer server2 = new TestCallbackServer(port, frame -> {
                if (frame.getFrameType() == CallbackFrame.FrameType.FINAL) {
                    receivedFinalLogIds.add(frame.getLogId());
                }
            }, decodeErrors)) {
                Awaitility.await().atMost(Duration.ofSeconds(10))
                        .untilAsserted(() -> {
                            assertThat(client.isConnected()).isTrue();
                            assertThat(receivedFinalLogIds).hasSize(10);
                        });
                assertThat(client.getReconnectCount()).isGreaterThanOrEqualTo(1);
                assertThat(decodeErrors.get()).isZero();
            }
        } finally {
            client.destroy();
        }
    }

    @Test
    void multiCoreEndpointsFailOverAutomaticallyWhenPrimaryNodeDies() throws Exception {
        AtomicInteger decodeErrors = new AtomicInteger(0);
        Set<Long> receivedOnCore2 = ConcurrentHashMap.newKeySet();

        TestCallbackServer core1 = new TestCallbackServer(0, frame -> { }, decodeErrors);
        TestCallbackServer core2 = new TestCallbackServer(0, frame -> {
            if (frame.getFrameType() == CallbackFrame.FrameType.FINAL) {
                receivedOnCore2.add(frame.getLogId());
            }
        }, decodeErrors);

        NettyResultClient client = new NettyResultClient(
                List.of(
                        InetSocketAddress.createUnresolved("127.0.0.1", core1.port()),
                        InetSocketAddress.createUnresolved("127.0.0.1", core2.port())),
                "worker-ha", 4096, 8192, 64, 100, 500);
        client.init();
        try {
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(client::isConnected);
            assertThat(client.getActiveEndpoint().getPort()).isEqualTo(core1.port());

            // Kill Core 1 -> client must fail over to Core 2 and flush buffered FINAL frames
            core1.close();
            long now = System.currentTimeMillis();
            for (long id = 1; id <= 5; id++) {
                client.sendFrame(CallbackFrame.finalResult(
                        id, 99L, "worker-ha", JobLogStatus.SUCCESS, 0, 0, 1, now, now + 5, "failover-" + id));
            }

            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(client.isConnected()).isTrue();
                assertThat(client.getActiveEndpoint().getPort()).isEqualTo(core2.port());
                assertThat(receivedOnCore2).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L);
            });
            assertThat(decodeErrors.get()).isZero();
        } finally {
            client.destroy();
            core2.close();
        }
    }
}
