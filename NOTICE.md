# 第三方组件与许可说明

本项目（XXINYYY ADBlocker）在构建和运行时使用或分发以下第三方内容。

## mihomo

- 项目：MetaCubeX / mihomo
- 许可证：GNU General Public License v3.0
- 源码：https://github.com/MetaCubeX/mihomo
- 本项目内对应源码：`third_party/mihomo/`
- 版本：v1.19.36
- 用途：
  - Root 模式的内核二进制；
  - 隧道模式 `VpnService` 使用的内核二进制。

本项目的 `scripts/build-deps.sh` 从 `third_party/mihomo` 源码构建这两个二进制。mihomo 的许可证全文见 `third_party/mihomo/LICENSE`。

## vpnhelper

- 源码：`vpnhelper/main.go`
- 许可证：GPL-3.0-only（与项目整体一致）
- 用途：通过 Unix socket / `SCM_RIGHTS` 接收 `VpnService` 创建的 TUN fd，设置固定 fd 后 exec mihomo。

## 广告规则列表

应用内置初始规则，并会在运行时从上游更新。规则文件及其版权归各自作者所有；请以其上游仓库的许可证为准。

### AWAvenue Ads Rule

- 项目：TG-Twilight / AWAvenue-Ads-Rule
- 仓库：https://github.com/TG-Twilight/AWAvenue-Ads-Rule
- 规则文件头中的许可链接：https://github.com/TG-Twilight/AWAvenue-Ads-Rule/blob/main/LICENSE

### anti-AD

- 项目：privacy-protection-tools / anti-AD
- 仓库：https://github.com/privacy-protection-tools/anti-AD
- 上游项目声明为 MIT License

### 小报告

- 来源：https://bufanche.com/tools/xiaobaogao/
- 上游项目：https://github.com/bufanche/xiaobaogao
- 规则通过 bufanche.com 提供，版权归 bufanche 所有

## 其他

- Android SDK / Android 系统组件归 Google 及相关权利人所有。
- 本项目与 MetaCubeX、KernelSU、AWAvenue、anti-AD、小报告等项目之间没有隶属或合作关系。

如果认为本项目中的某段内容侵犯了你的权利，请通过 GitHub Issues 联系维护者处理。
