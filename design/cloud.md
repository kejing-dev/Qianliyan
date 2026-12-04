# 千里眼 · 公网链路（cloud）

> 2026-12-04。接在 `networking.md` 后面：那份文档里的方案 A（头显自己当服务器，同一 Wi-Fi）已经做完并在真机验过；这份讲怎么让头显和专家**不在同一个网络**也能连，对应那份文档里的方案 B（WebRTC + 信令 + TURN）。
>
> 状态：信令服务、专家网页的公网模式、头显端接入（`CloudLink`）、部署脚本都已写完；本机端到端测试通过，包括模拟器上的真 App 走 TURN 中继。**还没部署到公网，没上过头显真机。** 见文末「验证」。

## 1 · 结构

```
头显（千里眼 App）                 云主机（一台 GCE 虚拟机）                     专家（任何浏览器）
      │   wss /signal      ┌──────────────────────────────────┐      https /  +  wss /signal   │
      ├───────────────────▶│ haproxy :443  按 TLS 域名分流        │◀──────────────────────────────┤
      │                    │   ├─ <host>      → caddy → node :8787（配对 + 信令 + 专家网页）       │
      │                    │   └─ turn.<host> → coturn :5349（TURN over TLS）                     │
      │                    │ coturn :3478 udp/tcp（TURN / STUN）                                  │
      │                    └──────────────────────────────────┘                                │
      │                                                                                        │
      └──────────── WebRTC：视频（头显→专家）、语音（双向）、数据通道（原有 JSON 协议）──────────────┘
                    能直连就直连（P2P，不经过云主机）；直连不了才走 coturn 中继
```

- 两端都是**往外连**，谁都不用开端口，所以不挑网络：家里、公司、手机热点、蜂窝网都行。
- 云主机只做三件事：按 6 位连接码把两端配上对、转发协商信息（SDP / ICE）、在直连失败时中继媒体。画面、语音、笔迹本身是两端之间加密的（DTLS-SRTP），云主机解不开。
- 中继同时开在 `udp/3478`、`tcp/3478` 和 `tcp/443（TLS）`。很多酒店、工厂、访客网络只放行 443，所以 443 这一路是「任何网络都能连」的兜底。
- 应用层协议没变：`networking.md` §5 那套 JSON（`hello / welcome / state / stroke.* / …`）原样跑在数据通道上，头显仍然是状态的权威。变的只有传输：画面从「WebSocket 上的 JPEG」变成视频轨道，语音从「WebSocket 上的 PCM」变成音频轨道（Opus，回声消除和抖动缓冲用 WebRTC 自带的）。
- 同一 Wi-Fi 的直连方式（方案 A）保留，不依赖云，断网也能用。

## 2 · 配对流程

1. 头显连上 `wss://<host>/signal`，发 `host`，服务器回 `room{code, ice}`：`code` 是 6 位连接码，`ice` 是 STUN / TURN 地址和一组 4 小时有效的临时凭据。配对卡显示网址和连接码。
2. 专家打开 `https://<host>/`，输连接码。页面发 `join{code}`，服务器回 `joined{ice}`，并告诉头显 `peer{on:true}`。
3. 专家页发 `restart` 要一个 offer；头显建 `RTCPeerConnection`（加视频、麦克风、数据通道 `qly`），发 `offer`；专家页回 `answer`；两边互发 `candidate`。
4. 数据通道一开，专家页在上面发 `hello{pin: 连接码}`，之后和局域网模式完全一样。
5. 断线：媒体断了就再走一遍第 3 步（同一个会话，头显保留 30 秒状态）；信令断了但媒体还在，不影响通话，后台悄悄重连信令。

规则：一个房间同时只有一个专家；连错码 8 次锁 5 分钟（按来源地址）；头显掉线 60 秒内可以拿回原来的连接码；房间 12 小时不活动自动关。

完整消息表在 `cloud/server.js` 开头。

## 3 · 头显端

`platform/net/CloudLink.kt`，对会话状态机来说它和 `AssistServer` 长得一样（同一个 `Listener`：`onHello`、`onMessage`、`onExpertGone`、`onAudioLink`），所以状态机几乎没动，只是把「发消息」从 `server.send` 换成了两条链路都发的 `tell`。

- 依赖：`io.getstream:stream-webrtc-android`（预编译的 libwebrtc，不需要 Google 服务）和 OkHttp（信令的 WebSocket）。APK 因此大了约 13 MB。
- 画面：相机源在 JPEG 编码前多给一路原始帧（`CameraSource.Listener.onRawFrame`），`CloudLink` 转成 I420 推给视频轨道，由 WebRTC 编码（上限 2.5 Mbps、15 fps）。局域网那路 JPEG 照旧。
- 语音：公网专家用 WebRTC 自己的采集、回声消除和播放，`VoiceEngine` 不启动；通话期间同样切到通话音频模式并选内置扬声器。没有麦克风权限时只收不发。
- 连接码就是这条链路的 PIN：`hello{pin}` 在数据通道上照常走一遍，头显自己再核对一次。会话结束后头显关掉房间重开一个，连接码随之更换（和局域网 PIN 一样）。
- 配对卡：配置了云端地址时，下半块原来的「连不上？」提示换成公网地址 + 连接码。

构建时用 Gradle 属性指定云端地址，不写进仓库：

```bash
./gradlew assembleDebug -Pqly.cloudUrl=https://<host>            # 或环境变量 QLY_CLOUD_URL
# 可选：-Pqly.cloudKey=…（对应服务器的 qly-host-keys）
```

不指定就是空，公网链路关闭，App 和以前一样只走局域网。调试命令（debug 包）：`cloud` s=`url http://10.0.2.2:8787`｜`url default`｜`relay on|off`（只走中继）｜`off`；`dump` 里有 `cloudStatus / cloudCode / cloudLinked / cloudRoute`。

## 4 · 为什么选这条路

判断标准两条：电脑网页和头显都能连；两端在不同公网、不同 Wi-Fi（对称 NAT、蜂窝网）下也能连。第二条意味着**只有 STUN 不够，必须有中继**。

| 方案 | 固定月费 | 流量费 | 优点 | 缺点 |
| --- | --- | --- | --- | --- |
| **A. 自建：GCE 一台小机器跑信令 + coturn（推荐）** | e2-small 约 17 美元（机器 12.2 + 公网 IP 3.7 + 10 GB 盘 1.0） | 只有走中继的通话才有：约 0.12 美元 / GB，一路 1–1.5 Mbps 的通话约 0.05–0.08 美元 / 小时；直连的通话 0 | 全在自己的项目里；网页端零依赖（浏览器原生 WebRTC）；能直连时延迟最低；代码量小、看得懂 | 自己管一台机器（证书自动续，系统更新要管）；单区域，离得远的用户中继延迟高 |
| B. 自建 LiveKit（开源 SFU，同一台机器） | 同上 | 所有通话都过服务器，约 0.05–0.08 美元 / 小时 | 多人、录制、SDK 管重连 | 两端都要带 SDK；1 对 1 用不上 SFU，反而多一跳 |
| C. 托管：LiveKit Cloud | 免费档每月 5,000 分钟、50 GB；之后 50 美元 / 月起 | 含在套餐里 | 不用管服务器，全球节点 | 多一个账号和第三方；仍然需要一个自己的小服务发 token |
| D. 只把中继换成托管 TURN（Cloudflare Realtime TURN） | 信令仍要一台机器或 Cloud Run | 0.05 美元 / GB（免费额度官方文档两处说法不一致） | 中继节点全球都有，离用户近 | 多一个账号；信令还是要自己托管 |

选 A 的理由：这是 1 对 1 的通话，P2P 能直连的时候既最快又不花流量费；A 的服务端只有一个 Node 文件加标准的 coturn，将来要换成 C 或 D，只需要换 ICE 配置或传输层，应用协议不动。**如果以后两端主要在中国大陆**，GCP 的美国机器不合适（延迟高、线路不稳），那时该换国内的云或声网 / 火山这类服务（`networking.md` 的方案 D）。

价格来源见文末，查询日期 2026-12-04；Compute Engine 的机器价格取自第三方镜像页（官方价格页当时打不开），以控制台账单为准。

## 5 · 部署

一台 Debian 13 的 GCE 虚拟机，把 `cloud/deploy/startup.sh` 作为启动脚本。脚本做的事写在它的开头。

需要的 GCP 资源：

| 资源 | 规格 |
| --- | --- |
| 虚拟机 | `e2-small`，`us-west1`，Debian 13，10 GB 平衡盘，网络标签 `qianliyan` |
| 固定公网 IP | 1 个，区域 `us-west1`（证书和域名都绑在这个 IP 上，不能用临时 IP） |
| 防火墙规则（只对标签 `qianliyan`） | 入站 `tcp:80,443,3478`、`udp:3478`、`udp:49160-49400`，来源 `0.0.0.0/0` |

暴露了什么：80 / 443 是网页和信令（公开的，谁都能打开专家页，但没有连接码进不了房间）；3478 和 49160–49400 是 TURN（要凭据才能用，凭据只发给进了房间的两端，4 小时过期；中继禁止连内网和元数据地址）。SSH（22）沿用项目默认规则，这份方案不新开。

命令行（装了 `gcloud` 的话）：

```bash
gcloud compute addresses create qianliyan-ip --region us-west1
gcloud compute firewall-rules create qianliyan-in --direction INGRESS --target-tags qianliyan \
  --allow tcp:80,tcp:443,tcp:3478,udp:3478,udp:49160-49400 --source-ranges 0.0.0.0/0
gcloud compute instances create qianliyan-cloud --zone us-west1-a --machine-type e2-small \
  --image-family debian-13 --image-project debian-cloud --boot-disk-size 10GB --tags qianliyan \
  --address qianliyan-ip --metadata qly-ref=main --metadata-from-file startup-script=cloud/deploy/startup.sh
```

没有域名也能跑：脚本默认用 `<IP 换成短横线>.sslip.io`（例如 `34-1-2-3.sslip.io`）当主机名，Let's Encrypt 能给它签证书。有自己的域名时，加两条 A 记录（`qly.example.com` 和 `turn.qly.example.com` 都指向那个 IP），再给虚拟机加元数据 `qly-host=qly.example.com`，重启即可。

密钥：TURN 密钥在虚拟机第一次启动时现场生成，只存在 `/etc/qianliyan/cloud.env`（root，0600），不进 git，也不出那台机器。谁能开房间：设元数据 `qly-host-keys`（逗号分隔的密钥），App 构建时用 `-Pqly.cloudKey=…` 带上其中一个，头显在 `host` 消息里出示。**正式用一定要设**——不设的话，任何找到这台服务器的人都能开房间、拿到中继凭据（有配额和每路 4 Mbps 的上限，但流量费是你的）。密钥打在 APK 里能被拆出来，所以它只是第一道门槛；更稳的做法是以后让开房间和许可证挂钩（激活过的设备才发凭据）。

本地开发：

```bash
cd cloud && npm install
npm run dev          # http://localhost:8787 ，/dev/host 是「假头显」页
npm test             # 信令规则
npm run e2e          # 两个无头 Chrome，强制中继（需要 brew install coturn）

# 用模拟器 / 头显上的真 App 当头显端（App 用 -Pqly.cloudUrl=http://10.0.2.2:8787 构建，另起 coturn 和 npm run dev）：
CODE=<配对卡上的连接码> BASE=http://localhost:8787 node test/e2e.mjs
```

## 6 · 验证

| 项 | 状态 |
| --- | --- |
| 信令规则（连接码、错码锁定、单专家、头显掉线拿回房间、转发） | ✓ `npm test`，5 项 |
| 端到端：连接、画面、双向笔迹、双向语音、断线重连回同一会话、结束 | ✓ `npm run e2e`，16 项，本机 |
| 两端都只走 TURN 中继（`iceTransportPolicy: "relay"`）也能通 | ✓ 同上，本机 coturn，两端选中的候选都是 `relay`；连接耗时约 0.5 秒 |
| 专家页在真实浏览器里的样子（公网模式） | ✓ 应用内浏览器，直连，15 fps |
| 头显 App（PICO 6.1 模拟器，合成画面）经云端链路：配对卡出连接码、专家页强制中继连入、画面（VP8，640 × 360）、专家笔迹到头显、语音包双向、专家页刷新后回到同一会话、结束后头显换新连接码 | ✓ `CODE=… node test/e2e.mjs`，13 项，2026-12-04；连接耗时约 0.8 秒 |
| 加了公网链路之后，原来的 USB / 局域网模式 | ✓ 模拟器 + `adb forward`：12 fps，语音通 |
| 部署到 GCE、证书签发、443 上的 TURN-TLS | **未做**（等费用确认）。`startup.sh` 没在真机器上跑过 |
| 真正跨公网（两端不同运营商 / 蜂窝网）、对称 NAT | **未做**，部署后用 `node test/e2e.mjs https://<host>` 加手机热点测 |
| 头显真机（Swan）：硬件编码器选了什么、真实画面 1024 × 768 的码率和帧率、WebRTC 的回声消除、外放路由 | **未做** |

`npm run e2e` 里的「头显」是 `cloud/dev/fake-host.html`：一个浏览器页面，发合成画面和提示音，回应协议。模拟器那一项用的是真 App，但模拟器没有摄像头和麦克风，画面是合成的，语音只验证了包在流动。

## 7 · 价格来源

- 外网 IP、出站流量：<https://cloud.google.com/vpc/network-pricing>
- 磁盘：<https://cloud.google.com/compute/disks-image-pricing>
- 机器（第三方镜像，2026-11-29）：<https://gcloud-compute.com/us-west1/e2-small.html>
- LiveKit Cloud：<https://livekit.com/pricing>
- Cloudflare Realtime TURN：<https://developers.cloudflare.com/realtime/turn/>
