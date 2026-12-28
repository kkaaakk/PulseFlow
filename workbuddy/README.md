# WorkBuddy 本地只读验证

## 案例与需求假设

主案例为[神策披露的中商惠民商超客户召回](https://www.prnasia.com/story/179925-1.shtml)。报道展示一个月未订货的约 166 家重点客户，属于当时筛选出的商户群体。未通过 App 订货也可能只是转到其他渠道。业务启发是先确认统计范围，再决定是否召回。企业总活跃用户、日事件量、活动频率未从该材料核实。

参照 [GrowingIO 护肤品牌案例](https://www.growingio.com/news/367)。匿名品牌有千万级会员、250 多个专柜，按注册后第 7、30 天触达并设对照组。两个时间点不能推算月活动量。日事件量未知。会员存量与主案例筛选人数不可直接比较。

以上均为厂商披露。未开展访谈，未验证容量匹配。拟验证运营人员能否快速核对上周全平台营销点击人数。该查询只验证数据接入，无法识别未购人群、评价单次召回或证明增量。

## 接入说明

仅限可信单机、隔离测试数据。Python 3.12 下在本目录执行以下命令。

    python -m venv .venv
    .venv/Scripts/python.exe -m pip install mcp==1.29.0 httpx
    .venv/Scripts/python.exe smoke.py

以上为 Windows 示例，Linux 用 .venv/bin/python。smoke.py 启动真实 stdio 子进程和模拟 HTTP 后端，不需要密钥。

实机需先运行同机 Java 测试服务。将其 PULSEFLOW_AGENT_INTERNAL_TOKEN 的测试值保存至 server.py 同目录的 .java-token，仅允许运行账户读取，勿放入提示词、客户端配置或版本库。该共享凭证可调用其他内部接口，同账户进程可能读取。禁用客户端对密钥目录的文件及终端访问，不能隔离时仅用模拟服务。不要使用生产密钥。

WorkBuddy 添加本地 stdio 服务 pulseflow。命令填虚拟环境 Python 绝对路径，参数仅填 server.py 绝对路径，环境变量 PULSEFLOW_LOCAL_PORT 填 Java 本机端口。调用日志写 stderr，记录工具和状态。stdio 依靠本机账户隔离，未实现多用户身份鉴别。不要公开内部端点。

验收时提问“请调用 previous_week_clickers，给出上周营销去重点击人数和统计时间范围”。对照 Java POST /internal/v1/agent-tools/metrics/query 的同窗 CLICKS。预期仅有起止时间与人数，无明细、草稿、发布或审批工具。再用失效测试令牌确认拒绝访问。无行、告警、非法值均报错，不推断为零。实机结果待记录。
