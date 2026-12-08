package am.trade.analytics.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;

import java.nio.charset.StandardCharsets;

/**
 * Redis configuration for trade sampling strategy
 */
@Configuration

public class RedisConfig {

    @Value("${spring.data.redis.key-prefix:${REDIS_KEY_PREFIX:}}")
    private String redisKeyPrefix;

    /**
     * Creates a RedisTemplate bean for storing sampling statistics
     * 
     * @param connectionFactory the Redis connection factory
     * @return a configured RedisTemplate
     */
    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        String prefix = redisKeyPrefix == null ? "" : redisKeyPrefix.trim();
        StringRedisSerializer keySerializer = prefix.isEmpty()
                ? new StringRedisSerializer()
                : new PrefixedKeySerializer(prefix.endsWith(":") ? prefix : prefix + ":");
        template.setKeySerializer(keySerializer);
        template.setValueSerializer(new GenericJackson2JsonRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(new GenericJackson2JsonRedisSerializer());
        template.afterPropertiesSet();
        return template;
    }

    private static final class PrefixedKeySerializer extends StringRedisSerializer {
        private final String prefix;

        private PrefixedKeySerializer(String prefix) {
            super(StandardCharsets.UTF_8);
            this.prefix = prefix;
        }

        @Override
        public byte[] serialize(String key) {
            if (key == null) {
                return null;
            }
            return super.serialize(key.startsWith(prefix) ? key : prefix + key);
        }

        @Override
        public String deserialize(byte[] bytes) {
            String value = super.deserialize(bytes);
            if (value != null && value.startsWith(prefix)) {
                return value.substring(prefix.length());
            }
            return value;
        }
    }
}
