# 故障补验启动修复与续验

原始运行：`evidence/phase8/closeout-20261203-200141-332`。

| 范围 | 已核对状态 |
| --- | --- |
| 当前业务/P02 | Phase3 93 PASS、Phase7 178 PASS；应用指纹与当前版本一致，原始日志 SHA256 保持一致 |
| 故障环境启动 | 基础依赖、业务服务与两个同伴实例已经 healthy |
| 故障用例 | 首次 HTTP 健康检查出现脚本异常，F01–F19 新时序尚未开始 |
| 清理 | `missing-fault-timings-interrupted-cleanup.json` 确认本轮独立项目清理退出码为 0 |
| P03/P04 | 本轮尚未执行，等待故障补验完成 |

原因是 `fault_suite.py` 同时使用 `import http.client` 和 `def http(...)`，函数覆盖了模块名，导致 `http.client.HTTPConnection` 与异常处理器报 `'function' object has no attribute 'client'`。帮助函数已更名为 `http_request`，并新增实际回环 HTTP 请求、连接中断重试、控制器请求及清理路径回归。失败时同时保存完整 traceback 与具体阶段。

验证结果：6 项 HTTP 回归通过、21 项验收判定回归通过；Python 编译与 PowerShell 参数解析通过。续验已独立核验旧业务结果及当前应用内容，不重跑已经通过的两套业务回归。

```powershell
Set-Location E:\Projects\Stayora
.\scripts\verify-final-acceptance.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -ResumeFrom .\evidence\phase8\closeout-20261203-200141-332
```

命令应首先显示 `[REUSE] business-P02 passed: Phase3 93 + Phase7 178; application content unchanged`。此后运行故障补验、P03/P04，并生成新的 `closeout-*` 报告。真实补验尚未通过前，整体状态仍为未通过；P01 与 Delivery 的既有通过结论保持不变。
