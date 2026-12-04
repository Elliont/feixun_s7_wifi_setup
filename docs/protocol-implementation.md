# 多机型配网实现依据

依据：用户提供的 `派健康-配网与数据接收源码new.zip`。下文路径相对于压缩包顶层目录。旧包中原有 628 个 Java 文件与新包对应文件内容一致；新包增加的原厂参考实现用于消除混淆和文档歧义。

## 型号分流

`sources/com/lstech/balance/pages/wificonfig/ChoiceWfcWayActivity.java`：S7 → Esptouch，S7PE → FlyLink，S9/H10 → BLE。S7P 没有独立枚举，与 S7 使用相同产品码。

## S7 / S7P

- `sources/ir/b.java`、`kr/e.java`：传入隐藏 SSID 模式 `true`。
- `sources/kr/a.java`：8ms 间隔，2s 引导帧、4s 数据帧窗口，发送 55s，接收收尾 15s，监听 18266、目标 7001，目标为 `234.x.x.x`。
- `sources/jr/b.java`：头、手机 IPv4、密码、SSID，BSSID 参与 CRC；原版没有新版 Espressif 库的 BSSID 扩展帧。本分支去除了旧项目库中的该扩展，使报文与所给源码一致。已直接编译原版 `jr/a.java`、`jr/b.java`、`mr/c.java` 生成 126 字节固定向量并逐字节对比。
- `sources/com/lstech/balance/pages/wificonfig/esp/a.java`：32 字节握手，CRC16/MODBUS 覆盖 `[2..27]`，`0x10` 为连上 AP，`0x20` 为确认服务器地址。
- `sources/jr/e.java`、`sources/l6/j.java`：48 字节回包，CRC 覆盖 `[2..43]`，向秤 IP 的 UDP 7550 重发 10 次、间隔 500ms。
- **更正文档/旧实现**：`jr/e.java` 的 `[4..11]` 固定为 `00 00 00 01 00 00 00 01`，不是回显收到的产品码；S7PE 也复用此构造器。收到包的产品码仍需用于型号过滤。

本版额外检查帧头和精确帧长。锁定首个匹配型号的 MAC 与来源 IP，只有已发送服务器地址后，来自该设备的 `0x20` 才算完成。监听窗口延长至 150s，避免原版 30s 接收超时早于广播结束。

## S7PE / FlyLink

交叉核对：

- `sources/com/lstech/balance/pages/wificonfig/fly/a.java:v9()`：`J(null, password, null, activity)`，`H(15, 100)`。
- `sources/s4/a.java`、`s4/b.java`、`s4/c.java`：编码器、CRC 表、UDP 发送器。
- `reference/sdk-longthink/com/longthink/api/FlyLink.java`、`a.java`、`b.java`：未混淆 SDK V2.1。
- `reference/app-phicare/com/phicomm/phicare/presenter/device/w.java`：同样调用 `startLink(null, password, null, context)`。

实际行为：

1. 凭据是密码，未传 SSID 和 AES 密钥。
2. 检查所有字节是否小于 64，决定直接 6-bit 符号或转换编码；不是所有密码都需要再打包。
3. 使用 CRC8/MAXIM 查表结果的低 6 位；帧头携带分组数、模式和密码长度。每组最多 8 个编码符号，保留原版首符号为零的省略和 CRC 为零的特殊处理。
4. 发送两遍 `767,768` 引导包，再发送数据包序列。信息存放在 **UDP 载荷长度** 中，`payload[0]=0x30`，其余字节为零，并非 `0x55` 填充。
5. 广播目标为手机 Wi-Fi 网段的广播地址、UDP 28888，发送器使用临时源端口；另开 28888 接收器按超时推进发送节奏，不解析路由器应答。
6. 收到 S7PE `0x10` 握手后停止 FlyLink，切换到与 S7 相同的服务器地址回包。

**没有路由器品牌限制**：两代发送实现均未使用路由器发现、鉴权或配置接口。原厂另有 `reference/app-phicare/.../transaction/phijoin/` 子系统才调用路由器接口，两者不应混淆。因此本版允许普通 2.4GHz Wi-Fi 下使用 S7PE，不要求“兼容 FlyLink 的路由器”。具体路由器/固件的无线兼容性仍需要设备实测，不据静态源码保证所有组合都成功。

本版保留源程序的 15ms 帧间隔、100ms 接收超时和周期性 1s 等待，整体握手窗口调整为 60s，使用协程取消和每轮独立 socket 修复原版线程结束/重复配网问题。

156 个测试向量来自直接编译未混淆 SDK 的两个编码方法及原版 CRC 查表（只补齐外部常量），不由本项目的 Kotlin 编码器生成。原厂源码仅保留在本地参考目录，仓库中只存测试向量。

## S9 / H10 蓝牙

- `sources/t9/d.java`、`t9/m.java`：分别扫描名称包含 `PHICOMM S9` / `LAISITECH H10` 的设备。
- `sources/ma/c.java`：服务 `fff0`、写 `fff2`、通知 `fff1`。先开启 CCCD，再执行串行写入，不请求扩大 MTU。
- `sources/t9/d.java:j0()`：蓝牙 MAC 按字符串显示顺序拆为 6 字节；文档的“小端”表述不代表反转字节。
- `sources/ka/b.java`、`la/b.java`：`DB/BD | len | opcode | payload XOR MAC | plaintext XOR checksum`；最长 16 字节 payload。SSID/密码每片 15 个 UTF-8 数据字节，前置片数及片号，空密码也发送 `0x11` 分片头。
- 顺序：读 Wi-Fi MAC（13）→ 复位 Wi-Fi（10，`00`）→ SSID（1）→ 密码（2）→ 等待 Wi-Fi 结果（14）→ 下发服务器地址（11）→ 等待服务器连接结果（12）。本地配网不调用厂商云绑定。

### 必须更正的两处完成判据

文档称 opcode 12 和 14 可互作 Wi-Fi 结果，且 opcode 11 ACK 即配网完成；源码调用关系不支持这两个结论：

- `sources/t9/d.java` 内 `a9.c` 回调只接受 **14**；`fragment/a.java` 的 Wi-Fi 阶段使用它。
- `sources/t9/d.java:A()` 同时监听 **11 / 12**。11 表示地址已接受，停止 2s/4s 的重发；12 经解析映射成连接结果，调用 `a9.b.a(success, reason)`。
- `sources/com/lstech/balance/pages/wificonfig/fragment/a.java` 的内部类 `f`：`onSuccess()` 只记录“设置后台 ip 成功”，真正推进下一阶段的是 `a(boolean,int)` 的成功回调。

因此本版不会把单独的地址 ACK 显示为配网成功；缺少 12 时明确显示“已接收地址，但未确认连接成功”。密码失败后不下发服务器地址。通知预先缓存，避免 Wi-Fi 结果早于密码 ACK 到达时丢失。

不要求厂商账号，也不将上一台秤的 MAC 作为下一台秤的配网限制；扫描结果由用户选择。

## 服务器地址

各协议均只有 IPv4 + 两字节端口；手机允许输入域名，使用当前 Wi-Fi 的 DNS 解析、选择 IPv4，再写入设备。不支持固件端保存域名，也不宣称支持动态 DNS 自动更新。

## 待真机验证

S7/S7P Esptouch 与 UDP 完整流程、S7PE 在普通路由器上的 FlyLink、S9/H10 不同固件的 BLE 通知时序、Android 各厂商权限行为，以及目标称重服务对这些型号的登录/数据协议。自动化测试不能替代这些硬件验证。
