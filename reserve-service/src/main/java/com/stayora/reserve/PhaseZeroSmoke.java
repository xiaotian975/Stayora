package com.stayora.reserve;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.consumer.PullResult;
import org.apache.rocketmq.client.consumer.PullStatus;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageQueue;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import redis.clients.jedis.Jedis;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
@Profile("smoke")
public final class PhaseZeroSmoke implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(PhaseZeroSmoke.class);
    private static final String ID = "stayora-phase0";
    private static final String VALUE = "probe-v1";
    private static final String TOPIC = "StayoraPhase0";
    private final JdbcTemplate jdbc;
    private final RestClientBuilder elasticsearch;
    private final ObjectMapper json;
    private final Environment environment;

    public PhaseZeroSmoke(JdbcTemplate jdbc, RestClientBuilder elasticsearch, ObjectMapper json,
                          Environment environment) {
        this.jdbc = jdbc;
        this.elasticsearch = elasticsearch;
        this.json = json;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        boolean readOnly = args.containsOption("check-persistence");
        if (!readOnly) {
            jdbc.update("INSERT INTO phase0_smoke (probe_id, probe_value) VALUES (?, ?) "
                    + "ON DUPLICATE KEY UPDATE probe_value = ?", ID, VALUE, VALUE);
        }
        require(VALUE.equals(jdbc.queryForObject(
                "SELECT probe_value FROM phase0_smoke WHERE probe_id = ?", String.class, ID)), "MySQL");
        LOG.info("phase0_mysql_ok");

        checkRedis("STAYORA_REDIS_STATE_HOST", readOnly);
        if (!readOnly) {
            checkRedis("STAYORA_REDIS_CACHE_HOST", false);
        }

        checkRocketMq(readOnly);
        checkElasticsearch(readOnly);
        LOG.info("phase0_smoke_ok persistenceCheck={}", readOnly);
    }

    private void checkRedis(String hostKey, boolean readOnly) {
        try (Jedis redis = new Jedis(environment.getRequiredProperty(hostKey), 6379, 3000)) {
            if (!readOnly) {
                Object result = redis.eval("return redis.call('SET', KEYS[1], ARGV[1])",
                        Collections.singletonList(ID), Collections.singletonList(VALUE));
                require("OK".equals(result), hostKey + " Lua");
            }
            require(VALUE.equals(redis.get(ID)), hostKey + " GET");
            LOG.info("phase0_redis_ok instance={}", hostKey);
        }
    }

    private void checkRocketMq(boolean readOnly) throws Exception {
        String namesrv = environment.getRequiredProperty("STAYORA_MQ_NAMESRV");
        DefaultMQProducer producer = new DefaultMQProducer("StayoraPhase0Producer");
        producer.setNamesrvAddr(namesrv);
        producer.setVipChannelEnabled(false);
        DefaultMQPullConsumer consumer = new DefaultMQPullConsumer("StayoraPhase0Consumer");
        consumer.setNamesrvAddr(namesrv);
        consumer.setVipChannelEnabled(false);

        try {
            producer.start();
            consumer.start();
            MessageQueue queue = findProbeQueue(producer);
            long endOffset = consumer.maxOffset(queue);
            long firstOffset = Math.max(0, consumer.minOffset(queue));
            long offset = endOffset - 1;
            if (endOffset <= firstOffset && !readOnly) {
                offset = producer.send(new Message(TOPIC, "probe", ID, VALUE.getBytes(UTF_8)),
                        queue, 5000).getQueueOffset();
            }
            require(offset >= firstOffset, "RocketMQ probe message exists");
            requireProbeMessage(consumer, queue, offset);
            LOG.info("phase0_rocketmq_ok broker={} offset={}", queue.getBrokerName(), offset);
        } finally {
            consumer.shutdown();
            producer.shutdown();
        }
    }

    private MessageQueue findProbeQueue(DefaultMQProducer producer) throws InterruptedException, MQClientException {
        for (int attempt = 0; ; attempt++) {
            try {
                List<MessageQueue> queues = producer.fetchPublishMessageQueues(TOPIC);
                require(queues.size() == 1, "RocketMQ probe topic queue count");
                return queues.get(0);
            } catch (MQClientException cause) {
                if (attempt >= 19) {
                    throw cause;
                }
                Thread.sleep(1000);
            }
        }
    }

    private void requireProbeMessage(DefaultMQPullConsumer consumer, MessageQueue queue, long offset) throws Exception {
        for (int attempt = 0; attempt < 10; attempt++) {
            PullResult result = consumer.pull(queue, "*", offset, 1, 3000);
            if (result.getPullStatus() == PullStatus.FOUND) {
                Message message = result.getMsgFoundList().get(0);
                require(ID.equals(message.getKeys()) && VALUE.equals(new String(message.getBody(), UTF_8)),
                        "RocketMQ probe message contents");
                return;
            }
            Thread.sleep(300);
        }
        throw new IllegalStateException("Phase 0 probe did not become readable: RocketMQ");
    }

    private void checkElasticsearch(boolean readOnly) throws Exception {
        String document = "/stayora-phase0/_doc/" + ID;
        try (RestClient client = elasticsearch.build()) {
            if (!readOnly) {
                Request write = new Request("PUT", document);
                write.addParameter("refresh", "wait_for");
                write.setJsonEntity("{\"probeValue\":\"" + VALUE + "\"}");
                client.performRequest(write);
            }
            Response response = client.performRequest(new Request("GET", document));
            try (InputStream body = response.getEntity().getContent()) {
                JsonNode source = json.readTree(body).path("_source");
                require(VALUE.equals(source.path("probeValue").asText()), "Elasticsearch");
            }
        }
        LOG.info("phase0_elasticsearch_ok");
    }

    private static void require(boolean condition, String check) {
        if (!condition) {
            throw new IllegalStateException("Phase 0 probe failed: " + check);
        }
    }
}
