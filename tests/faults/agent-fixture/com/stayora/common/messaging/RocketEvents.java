package com.stayora.common.messaging;

import java.util.HashMap;
import java.util.Map;

/** Offline-only call shape; never included in the agent or application jar. */
public final class RocketEvents {
    public void consume(Message message, Handler handler) { }
    public static final class Handler {
        public final String group;
        public Handler(String group) { this.group = group; }
    }
    public static final class Message {
        private final Map<String,String> properties = new HashMap<>();
        private final String tags, keys;
        private int reconsumeTimes;
        public Message(String tags, String keys) { this.tags = tags; this.keys = keys; }
        public String getTags() { return tags; }
        public String getKeys() { return keys; }
        public void setReconsumeTimes(int value) { reconsumeTimes = value; }
        public int getReconsumeTimes() { return reconsumeTimes; }
        public void putUserProperty(String key, String value) { properties.put(key, value); }
        public String getUserProperty(String key) { return properties.get(key); }
    }
}
