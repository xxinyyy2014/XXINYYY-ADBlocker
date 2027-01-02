# XXINYYY ADBlocker

![Android 8+](https://img.shields.io/badge/Android-8.0%2B-brightgreen)
![arm64-v8a](https://img.shields.io/badge/ABI-arm64--v8a-blue)
![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-green)
![Version](https://img.shields.io/badge/Version-2.1.5-blue)

一个轻量的 Android 广告域名拦截工具，提供两种运行模式：

包名：`com.xxinyyy.adblocker`

- **隧道模式**：使用系统 `VpnService` + mihomo，无需 Root。
- **Root 模式**：使用 KernelSU（或其它提供 `su` 的 Root 环境）+ mihomo Root TUN。

应用只做广告域名连接拦截，**不进行 HTTPS 解密 / 中间人抓包**，也不需要无障碍服务或悬浮窗。

## 功能

- 首次启动选择拦截方式；隧道模式和 Root 模式可互相切换，切换前需关闭当前拦截。
- 规则来源：
  - [AWAvenue Ads Rule](https://github.com/TG-Twilight/AWAvenue-Ads-Rule)
  - [anti-AD](https://github.com/privacy-protection-tools/anti-AD)
  - [小报告](https://bufanche.com/tools/xiaobaogao/)
- 每日自动更新规则（也可手动更新），更新失败保留本地规则。小报告源站不可达时会自动改用本仓库 `rules-mirror/` 中的镜像（GitHub Actions 每日同步）。三路规则源重叠较多，本地会合并去重为单个规则集再交给内核加载，界面总规则数为去重后数量。按规则统计的归属与合并前一致：同一域名多路都能命中时，按 AWAvenue > anti-AD > 小报告 的优先顺序计入。
- 今日 / 本周 / 累计拦截统计、最近拦截、按规则统计和运行日志。
- 浅色 / 深色主题与多种主题色。
- 后台隐藏、常驻通知保活、电池优化不受限入口。
- 检测到其它 VPN 时自动停止拦截，避免两个 VPN 互相抢流量。
- Root 模式在系统默认网络接口发生变化时自动重启核心（例如 Wi-Fi 切到移动数据）。
- 首次选择隧道模式时清理旧版本遗留的 Root 核心进程，避免未选模式时卡在“请先关闭拦截”。
- 主题色同时作用于页面背景、卡片和系统栏，而不只是按钮。
- 设置内提供“关于”页面：应用信息、更新检查、GitHub 源码与许可入口，以及日志存储开关。

## 两种模式

| | 隧道模式 | Root 模式 |
| --- | --- | --- |
| Root 权限 | 不需要 | 需要 KernelSU 或可用的 `su` |
| 原理 | `VpnService` 把 TUN fd 交给 mihomo，使用 gvisor 栈 | mihomo 创建 Root TUN |
| 系统 VPN | 需要授权 VPN 权限 | 不使用系统 VPN 服务 |
| 与其它 VPN | 不能同时使用；检测到其它 VPN 会自动停止拦截 | 检测到其它 VPN 会自动停止拦截 |
| 适用场景 | 无 Root 设备 | 已 Root 且不希望占用系统 VPN 的设备 |

## 系统要求

- Android 8.0（API 26）及以上。
- **仅支持 arm64-v8a**。
- 隧道模式需要授予系统 VPN 权限。
- Root 模式需要 KernelSU（或其它提供 `su` 的 Root 管理器）授权。

## 下载与安装

从本仓库的 **Releases** 下载最新 APK：

1. 安装 APK。
2. 首次打开时选择“隧道模式”或“Root 模式”。
   - 选择隧道模式：在系统弹窗中允许 VPN 连接。
   - 选择 Root 模式：在 KernelSU 中授予 Root 权限。
3. 回到首页打开“拦截开关”。

升级时保留数据即可覆盖安装；正式版与本地自行构建的 APK 签名不同，不能直接互相覆盖更新。

“关于 → 检查更新”发现新版后下载最新 Release 中固定文件名的 `XXINYYY-ADBlocker.apk`。发布新版本时请同时上传这个固定文件名，保证旧版本内的入口可用。

## 使用与限制

- 规则只能阻断规则集中声明的域名 / IP；它不会移除页面里的占位元素，也不能保证拦截所有广告。
- 不进行 HTTPS 解密，因此只做域名级拦截；同一域名下的正常内容和广告路径无法区分。
- 隧道模式会接管系统 VPN；无法与其他 VPN 同时工作。
- 规则列表由第三方维护，下载失败或源站变更可能导致规则无法更新。
- Root 模式依赖设备 Root 环境；未授权时会拒绝启动。
- 本项目没有在 Google Play 发布，安装包需自行下载。

## 隐私

- 没有账号系统、分析 SDK 或遥测上传。
- 统计和日志只保存在本机应用私有数据目录。
- 规则更新会向规则源地址发起 HTTPS 请求；应用本身不进行统计上传。下载只允许各规则源的白名单域名（重定向每一跳都校验），并有分源大小上限（anti 8 MiB、AWA / 小报告各 1 MiB），防止 DNS 劫持或镜像被篡改时塞入伪造规则。
- DNS 解析走 DoH 加密查询（主：DNSPod `doh.pub`，备：阿里 `dns.alidns.com`），不使用明文 DNS，避免本地网络 DNS 劫持污染解析结果；明文 IP（119.29.29.29 / 223.5.5.5）仅用于解析 DoH 服务器自身的域名，不回答用户查询。
- 应用内 mihomo 控制接口只监听 `127.0.0.1:19090`，用于本地状态检测和模式迁移。

## 构建

### 依赖

- Linux 环境
- JDK（提供 `javac` / `keytool`）
- Go 1.22+（用于构建 mihomo 和 `vpnhelper`）
- Android SDK：`aapt`、`javac`、`dalvik-exchange`、`zipalign`、`apksigner`
- 新版本 Go 可以通过 `GO` 环境变量指定
- Android 平台 jar 可通过 `ANDROID_JAR` 指定

本项目使用 Android build-tools 中的 `dalvik-exchange`（`dx`）；请确保它在 `PATH` 中。

### 生成内核和助手

仓库不提交体积较大的预编译内核和签名密钥。先构建依赖：

```bash
chmod +x scripts/build-deps.sh
./scripts/build-deps.sh
```

会生成：

- `assets/mihomo.bin`（Root 模式内核）
- `build-tools/libmihomo.so`（隧道模式内核）
- `build-tools/libvpnhelper.so`（TUN fd 传递助手）

mihomo 源码位于 `third_party/mihomo`，版本为 v1.19.36；它的 Go 模块依赖会在首次构建时下载。

### 构建 APK

```bash
# 默认 /opt/android-platform-34/android-34-ext12/android.jar
ANDROID_JAR=/path/to/android.jar ./build.sh
```

本地没有 `keystore.jks` 时，`build.sh` 会生成一个本地测试签名。发布版本必须使用维护者自己的私钥，不要把 `keystore.jks` 提交到仓库。

可用环境变量：

```bash
KS=/path/to/release.jks KS_PASS='...' KEY_ALIAS=... ./build.sh
```

构建产物为 `adblock-app.apk`。

## 项目结构

```
src/                  Java 源码（Activity、VpnService、引擎、统计等）
assets/ui/            WebView 界面（HTML/CSS/JS）
assets/rules/         初始广告规则
vpnhelper/            Go 编写、通过 SCM_RIGHTS 接收 TUN fd 的助手
third_party/mihomo/   mihomo v1.19.36 源码（GPL-3.0）
scripts/build-deps.sh 从源码构建内核和助手
build.sh              组装、签名 APK
```

## 更新记录

### 2.1.5

- 自动检查更新改为每次冷启动也检查一遍（另保留每天第一次打开 App 时检查）：有新版才弹窗提示，无更新或检查失败完全静默；点「稍后」的版本当天不再重复弹窗。

### 2.1.4

- 拦截日志扩容：保留 3 天、最多 50,000 条（此前 7 天 20,000 条），适应每日数万条拦截量且避免界面卡顿；日志修剪改为阈值批量删除并补索引，界面仍只加载最近 300 条。

### 2.1.3

- 设置中「电池不受限」改为与其他选项一致的开关样式，开关状态反映系统实际的电池优化豁免状态，点击跳转系统设置修改；描述改为「允许后台运行，避免系统清理导致拦截失效」。

### 2.1.2

- 新增每日自动检查更新：每天第一次打开 App 时自动检查 GitHub 最新版本，有新版弹窗提示（可立即更新或稍后），无更新或检查失败时完全静默，不弹窗不提示。

### 2.1.1

- 修复部分设备 Root 模式混合栈缺少 gVisor 导致拦截无效：Root 内核加入 with_gvisor 构建标签。
- 修复升级后仍运行旧内核：内核文件按大小与应用版本号判断是否重新解压（原子替换），模式切换时清理另一模式残留路由。

### 2.1.0

- 保活通知可选显示今日拦截数（设置 → 后台运行，默认关闭，每分钟刷新一次，手动打开 App 时立即刷新），可确认后台未被系统清理。
- 关于页更新入口整合：检查更新发现新版后可直接点击下载，另保留查看更新日志；按钮顺序调整为开放源代码许可、查看源代码、查看更新日志、检查更新；应用介绍移入关于页。
- 修复启动时主题色闪烁，首帧即应用保存的主题。
- 修复隧道模式断网：隧道内核加入 gVisor 构建标签（此前 TUN 无法启动），隧道模式 DNS 改回明文 DNSPod/阿里，VPN 绑定底层网络，自身流量无法排除出 VPN 时中止启动避免黑洞。
- Root 模式 DNS 改为 DNSPod DoH + Cloudflare DoH 双路，Meta/Google/GitHub 等境外域名经 nameserver-policy 走 Cloudflare DoH（明文 DNSPod 兜底），国内域名保持 DNSPod DoH；Root 内核带 gVisor（部分设备 mixed 栈需要，见 2.1.1）。
- 拒绝 QUIC（UDP 443）迫使 HTTP/3 回退 TCP，避免 TUN 栈上 UDP 443 卡死导致部分 App 反复重连（DNS 不受影响）。
- 调试区新增“导出日志到本地”，便于在 GitHub 提交 issue 时附上日志。

### 2.0.0

- 核心自恢复：核心进程意外死亡时自动重启，失败则清理路由并通知，避免 TUN 黑洞断网；看门狗需连续失败并确认进程死亡才介入，避免误杀。
- DNS 防劫持：核心 DNS 改走 DoH（DNSPod 为主、阿里为备），明文 DNS 仅作 DoH 域名引导。
- 规则合并去重：三路规则本地合并为单个规则集加载，按规则统计归属与合并前一致。
- 规则更新加固：分源下载上限、https 域名白名单、校验门槛、缩水拒绝与失败回滚；小报告源站不可达时自动使用仓库镜像。
- 更新不再卡界面：每路规则 25 秒总预算、整体 60 秒上限，异步更新不锁开关，失败保留旧规则并记录原因。
- Root 模式稳定性：网卡探测排除虚拟网卡，杀核心等待退出，停止时无条件清理残留路由。
- 控制器密钥改为每安装随机生成，明文流量仅放行本机。
- 修复内置小报告规则格式、vpnhelper fd 处理；新增开机恢复；降低轮询与统计查询功耗。

### 1.5.5

- 修复主题色只改变按钮、不改变背景的问题；背景、卡片和系统栏现在跟随主题色。
- 设置页新增“关于”入口；包含版本与更新检查、查看源代码、开放源代码许可、获取更新、直接更新和日志存储开关。
- “直接更新”会从 GitHub 最新 Release 下载固定文件名的 APK。

### 1.5.4

- 修复部分设备首次打开时被旧版本 Root 核心残留卡住的问题。
- 无 Root 时，应用会通过旧核心的本地控制接口让它退出并清理 TUN，再允许选择隧道模式。
- 尚未选择模式时，自动规则更新不会误重启旧核心。

### 更早

- 1.5.1：Root 模式监听默认网络接口变化并自动重启核心。
- 1.5.2：模式选择弹窗使用 VPN 钥匙 / `#` 图标。
- 1.5.0：加入无 Root 隧道模式与首次模式选择。

## 许可

本项目以 **GNU General Public License v3.0 only** 发布，详见 [LICENSE](LICENSE) 与 [NOTICE.md](NOTICE.md)。

应用随包分发了 GPL-3.0 的 mihomo 内核，因此需要使用兼容的 GPL-3.0 许可；对应的 mihomo 源码已放在 `third_party/mihomo`。

第三方规则和组件的版权归各自作者所有，详见 [NOTICE.md](NOTICE.md)。

## 免责声明

本项目按“现状”提供，不附带任何明示或暗示担保。广告拦截规则来自第三方，可能误拦或漏拦；使用本应用产生的任何影响由使用者自行承担。请遵守所在地区的法律法规和服务条款。
