# JMeter 营销事件链路

正式运行由 [Phase 02.4 套件](../campaign-cache-benchmark/README.md) 编排。使用的真实接口为 `POST /api/events`，测试服务和 JMeter 共用本次生成的 `X-PulseFlow-Event-Token`。JMX 校验 HTTP 200、响应中的业务码 200、`accepted` 和事件 ID。CSV 仅包含合成事件与 ID。

已启动隔离服务时，也可直接运行 CLI。确保 `--requests` 和 `-Jrequests` 相同，使用新 CSV、JTL 和报告目录。`local.properties` 中的 `sourceToken` 应与该实验服务的值相同。

```powershell
python testing/jmeter/generate.py --requests 1600 --run-id phase24-local --out events.csv
jmeter -n -t testing/jmeter/campaign-load-test.jmx -l result.jtl -e -o report `
  -q local.properties -Jhost=127.0.0.1 -Jport=28480 -Jthreads=20 -Jrequests=1600 `
  -Jramp=1 -Jinterval=50 -Jevents=events.csv -Jsample_variables=event_id
```

JMX 从所有线程共享的 CSV 读取请求，耗尽时停止。完整套件在每轮前重置隔离业务表、Redis 频控和资格状态，并检查上轮消费组已排空。每轮使用不同事件 ID，逻辑用户和事件分布按固定种子重建。分布沿用 k6 的 62% CONTENT_VIEW、17% ADD_CART、7% REMOVE_CART、10% ORDER_PAID 和 4% CLICK。每 4 个用户有 1 个匹配规则，每 10 个用户有 1 个开启免打扰。有效匹配每人产生一条站内信。ADD_CART 还产生一条隔日到期的延迟队列成员。

Kafka 原始 topic 使用 4 个分区及 `LogAppendTime`。事后按本轮位点范围逐条复核 Kafka 的 ID、可信来源标记和写入时间。每轮核对事件事实、逐用户小时桶计数、时长和金额、服务完成的决策、补偿、即时任务和发送回执、延迟队列以及两消费组的剩余 Lag。Kafka TPS 使用监听方法第一次进入到最后一次正常返回的单调时间窗口。原始消费组排空、触达消费组排空及完整业务持久化分别测量，均以 Kafka 最后一个本轮事件的写入时间为起点。位点与持久化边界按约 250 ms 轮询。HTTP QPS 仅使用 JMeter 实际采样窗口。决策百分位取真实的 Micrometer `pulseflow.campaign.decision` 累计桶差值，取最近秩所在桶的上界。

每轮文件包含 `events.csv`、`result.jtl`、`jmeter.log`、`jmeter-console.log`、`report/`、`broker-records.jsonl`、`samples.jsonl`、`launch.json` 和 `result.json`。响应断言失败、可信来源异常、未排空或校验不一致均使编排失败。Apache JMeter CLI 选项见 [官方手册](https://jmeter.apache.org/usermanual/get-started.html#non_gui)。
