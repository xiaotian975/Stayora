# F13 原生死信请求修复记录

当前结论：故障注入方式已修正并通过离线回归；真实故障及 P03/P04 尚待实际复验，整体验收保持未完成。

`closeout-20261203-211910-289` 中 F01–F12 均通过。F13 的业务处理故障、持久失败告警及 SENT 与业务效果的区分通过，但按原事件 ID 查询真实 Broker DLQ 超时。原证据保持不变。

根因是旧 EXHAUST 动作只修改消费端 `MessageExt.reconsumeTimes`。RocketMQ 4.9.4 的 `SendMessageProcessor` 通过请求携带的物理偏移重新读取存储消息，再将存储中的次数与请求的 `maxReconsumeTimes` 比较。客户端的次数修改没有改变该存储值，因此 Broker 继续原生退避；失败日志也显示后续重试，而 DLQ 查询报告该主题没有路由。

独立验收 agent 现在为选定消息附加本地规则标记。只有规则仍启用且消费组匹配时，才在原生 `MQClientAPIImpl.consumerSendMessageBack` 的入口把第六个参数从 5 改为 0。消费处理仍实际失败，Broker 负责正常存储真实死信；测试没有向 DLQ 复制或伪造消息，也没有修改应用 JAR 或全局消费者配置。清除规则后，同一已标记消息恢复正常重试上限。

F13 新增必要证据：原生发送回退请求中原事件 ID、消费组、原上限 5 与请求上限 0 必须全部吻合。随后仍必须按原事件 ID 查询真实 DLQ、清除注入规则、以原 ID 重投，并验证业务收敛、唯一凭证及失败告警消失。CLI 非零退出不能凭输出中的十六进制字符串被判成功。

本次完成：

- 18 项 Java agent 控制检查，验证实际方法体收到参数 0，其他消息、其他消费组及次数限制不受影响，清除规则后恢复参数 5。
- 14 个当前应用及依赖的真实类转换检查，包含 RocketMQ 原生发送回退方法；测试替身未加入 agent 或应用 JAR。
- 35 项故障工具回归及 23 项最终验收判定回归，共 58 项通过。
- 当前六个应用 JAR 的规范化内容、被测业务源码及原始业务日志核验通过，Phase3 93、Phase7 178 的通过证据仍有效。

证据目录：`evidence/phase8/acceptance-dlq-fix-20261203/`。本次工具进程访问 Docker Desktop 管道仍返回 `permission denied`，因此上述离线通过不表示真实 F13 或整体通过。

在本机可访问 Docker 的 PowerShell 运行：

```powershell
.\scripts\verify-final-acceptance.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -ResumeFrom .\evidence\phase8\closeout-20261203-211910-289
```

版本参考：[Broker 存储消息与重试判定](https://github.com/apache/rocketmq/blob/rocketmq-all-4.9.4/broker/src/main/java/org/apache/rocketmq/broker/processor/SendMessageProcessor.java)、[客户端原生发送回退请求](https://github.com/apache/rocketmq/blob/rocketmq-all-4.9.4/client/src/main/java/org/apache/rocketmq/client/impl/MQClientAPIImpl.java)。
