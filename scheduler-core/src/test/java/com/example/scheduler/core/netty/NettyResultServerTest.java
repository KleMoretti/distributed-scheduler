package com.example.scheduler.core.netty;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.util.JacksonUtil;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.codec.string.StringEncoder;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class NettyResultServerTest {

    @Test
    void decodes10000SpecialCharFramesAndFiltersHeartbeatsFromWebSocket() throws Exception {
        SimpMessagingTemplate wsTemplate = mock(SimpMessagingTemplate.class);
        NettyResultServer server = new NettyResultServer(wsTemplate, "127.0.0.1", 0);
        AtomicInteger validPayloads = new AtomicInteger(0);
        server.setFrameListener(frame -> {
            if (frame.getMessage() != null && frame.getMessage().contains("a,b\nc\"d")) {
                validPayloads.incrementAndGet();
            }
        });

        server.start();
        EventLoopGroup clientGroup = new NioEventLoopGroup(1);
        try {
            assertThat(server.getBoundPort()).isPositive();
            Channel ch = new Bootstrap()
                    .group(clientGroup)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel socketChannel) {
                            socketChannel.pipeline()
                                    .addLast(new LengthFieldPrepender(4))
                                    .addLast(new StringEncoder(StandardCharsets.UTF_8));
                        }
                    })
                    .connect("127.0.0.1", server.getBoundPort())
                    .sync()
                    .channel();

            int totalFinal = 10_000;
            int totalHeartbeat = 20;
            long now = System.currentTimeMillis();

            for (int i = 0; i < totalHeartbeat; i++) {
                ch.write(JacksonUtil.toJson(CallbackFrame.heartbeat("worker-1")));
            }
            for (int i = 0; i < totalFinal; i++) {
                CallbackFrame frame = CallbackFrame.finalResult(
                        (long) i, 1L, "worker-1", JobLogStatus.SUCCESS, 0, 0, 1,
                        now, now + 5, "idx=" + i + ",a,b\nc\"d");
                ch.write(JacksonUtil.toJson(frame));
                if (i % 100 == 0) {
                    ch.flush();
                }
            }
            ch.flush();

            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(server.getReceivedFrames()).isEqualTo(totalFinal);
                assertThat(server.getHeartbeatFrames()).isEqualTo(totalHeartbeat);
                assertThat(validPayloads.get()).isEqualTo(totalFinal);
            });

            verify(wsTemplate, times(totalFinal)).convertAndSend(eq("/topic/job-result"), anyString());
            ch.close().sync();
        } finally {
            clientGroup.shutdownGracefully(50, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            server.stop();
        }
    }
}
