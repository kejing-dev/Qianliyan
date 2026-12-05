# 千里眼 · 公网链路（cloud）

> 2026-12-04。接在 `networking.md` 后面：那份文档里的方案 A（头显自己当服务器，同一 Wi-Fi）已经做完并在真机验过；这份讲怎么让头显和专家**不在同一个网络**也能连，对应那份文档里的方案 B（WebRTC + 信令 + TURN）。
>
> 状态（2026-12-04）：已部署在 `https://136-87-9-88.sslip.io`（GCP `us-west1`，见 §5「当前部署」）。信令服务、专家网页的公网模式、头显端接入（`CloudLink`）都已写完，公网上的端到端测试通过，包括模拟器上的真 App。**还没上过头显真机，没在蜂窝网／对称 NAT 的真实现场测过。** 见文末「验证」。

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

密钥：TURN 密钥和「开房间密钥」都在虚拟机第一次启动时现场生成，只存在 `/etc/qianliyan/cloud.env`（root，0600），不进 git。开房间密钥决定谁能当头显端开房间、拿到中继凭据：在虚拟机上 `sudo grep HOST_KEYS /etc/qianliyan/cloud.env` 读出来，App 构建时用 `-Pqly.cloudKey=…` 带上（放 `~/.gradle/gradle.properties`，别进仓库），头显在 `host` 消息里出示。想自己指定就设元数据 `qly-host-keys`（逗号分隔，可以放多把）；设成 `open` 是不要密钥，只适合临时测试。密钥打在 APK 里能被拆出来，所以它只是第一道门槛（后面还有每个地址的房间数上限、中继配额和每路 4 Mbps 的上限）；更稳的做法是以后让开房间和许可证挂钩（激活过的设备才发凭据）。

### 当前部署（2026-12-04）

| 项 | 值 |
| --- | --- |
| 专家页／信令 | `https://136-87-9-88.sslip.io`（`wss://…/signal`） |
| TURN | `turn.136-87-9-88.sslip.io`：`udp/3478`、`tcp/3478`、`tls/443` |
| GCP 项目／虚拟机 | `mythical-device-509405-f2` · `qianliyan-cloud` · `us-west1-c` · e2-small · Debian 13 · 10 GB 平衡盘 · 不做快照、不装 Ops Agent |
| 固定 IP | `qianliyan-ip` = `136.87.9.88`（Premium 网络层） |
| 防火墙 | `qianliyan-in`：入站 `tcp:80,443,3478`、`udp:3478,49160-49400`，只作用于标签 `qianliyan` |
| 运行的代码 | 元数据 `qly-ref=main`（每次开机拉 `main` 的最新提交；2026-12-05 合并进 `main` 后从 `cloud-webrtc` 改过来，开机脚本的下载地址也一并改成 `main`） |
| 月费 | 控制台建机时的估价 13.23 美元（机器 12.23 + 盘 1.00），加固定 IP 约 3.65，合计约 17 美元；中继流量另计 |

构建连这台服务器的 App：`./gradlew assembleDebug -Pqly.cloudUrl=https://136-87-9-88.sslip.io -Pqly.cloudKey=<开房间密钥>`。

这台机器和项目里原有的 `instance-20260922-053956`（EgoKit Cloud）互不相干，没有动过那台。更新服务端代码：推到 `qly-ref` 指的分支，然后在控制台重启虚拟机（或 SSH 进去 `sudo google_metadata_script_runner startup`）。换成自己的域名见上文。不想要了：删虚拟机、释放 `qianliyan-ip`、删 `qianliyan-in` 三样即可，没有别的资源。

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
| 部署到 GCE：`startup.sh` 在全新的 Debian 13 上一次跑通，四个服务都在跑，两个域名的 Let's Encrypt 证书都签发了 | ✓ 2026-12-04，建机到健康检查 200 约 3 分钟 |
| 公网服务器 + 两端都只走中继（`?relay=1`，候选 `relay`／`relay`，udp） | ✓ `node test/e2e.mjs https://136-87-9-88.sslip.io`，16 项；连接约 1.8 秒 |
| 公网服务器 + 两端都只走 **443 上的 TURN-TLS**（`RELAY=tls`，模拟只放行 443 的网络） | ✓ 16 项，候选协议 `tls` |
| 模拟器上的真 App → 公网服务器，头显端和专家页都强制中继 | ✓ 13 项；保持 20 秒，12 fps，页面估算延迟约 60 ms |
| **两张不同的网**：头显 App（模拟器）在家庭宽带的 NAT 后面，专家页在 GCP 俄勒冈机房的无头 Chromium 里，不强制中继 | ✓ 13 项，ICE 选了直连（`srflx`／`srflx`），12 fps，页面估算延迟约 70 ms。测完已把 Chromium 从服务器上卸掉 |
| 蜂窝网、对称 NAT、公司防火墙等真实现场 | **未做**。上面「强制中继」的几项证明了直连不通时的那条路是好的，但没有在真的蜂窝网或企业网里跑过；最快的补法是手机开热点给头显，电脑留在 Wi-Fi 上 |
| 头显真机（Swan）：硬件编码器选了什么、真实画面 1024 × 768 的码率和帧率、WebRTC 的回声消除、外放路由 | **未做** |
| 长时间通话（中继凭据 4 小时过期后的重连）、多路并发、弱网下的画质 | **未做** |

观察到的：通话刚开始的一两秒，WebRTC 会先发低分辨率（见过 320 × 180），带宽探测上来后再升；笔迹用的是归一化坐标，不受影响。

`npm run e2e` 里的「头显」是 `cloud/dev/fake-host.html`：一个浏览器页面，发合成画面和提示音，回应协议。模拟器那一项用的是真 App，但模拟器没有摄像头和麦克风，画面是合成的，语音只验证了包在流动。

## 7 · 价格来源

- 外网 IP、出站流量：<https://cloud.google.com/vpc/network-pricing>
- 磁盘：<https://cloud.google.com/compute/disks-image-pricing>
- 机器（第三方镜像，2026-11-29）：<https://gcloud-compute.com/us-west1/e2-small.html>
- LiveKit Cloud：<https://livekit.com/pricing>
- Cloudflare Realtime TURN：<https://developers.cloudflare.com/realtime/turn/>
