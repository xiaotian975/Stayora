package org.apache.rocketmq.client.impl;

/** Records the argument received by the method body after instrumentation, without contacting a broker. */
public final class MQClientAPIImpl {
    public int requestedMaximum = -1;
    public void consumerSendMessageBack(String address, Object message, String group,
            int delayLevel, long timeout, int maximum) { requestedMaximum = maximum; }
}
