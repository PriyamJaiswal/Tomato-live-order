package com.tomato.live.dispatch;

import com.tomato.live.order.OrderService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class DispatchRedisConfig {
    @Bean
    RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            DispatchWorkerService dispatchWorkerService
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(
                (message, pattern) -> dispatchWorkerService.onNudge(),
                new ChannelTopic(OrderService.DISPATCH_NUDGE_CHANNEL)
        );
        return container;
    }
}
