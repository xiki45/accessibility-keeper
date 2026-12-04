# Accessibility Keeper

Android 无障碍服务保活工具。**被系统关掉/杀掉的第三方无障碍服务（如李跳跳、Minis 无障碍、MacroDroid 等），在数秒内自动恢复。**

- 包名 `com.accessibilitymanager` · 版本 `1.1.0` (versionCode 110) · minSdk 26 / targetSdk 35
- 14 个类、约 5100 行 Java，纯 framework API，**不依赖 Gradle / AndroidX**
- 产物：`build/keepalive.apk`（约 113 KB）

## 一、要解决的两个问题

系统关掉无障碍服务有两条完全不同的路径，只处理第一条是不够的：

| # | 现象 | 根因 |
|---|---|---|
| 1 | 设置里勾选没了 | 第三方安全软件 / 清理工具 / 应用互斥把目标从 `enabled_accessibility_services` 里抹掉 |
| 2 | **设置里勾选还在，服务却没在跑** | 进程被杀（LMK、系统清理）后，AOSP `AccessibilityManagerService` 把组件记进 `mCrashedServices`，`updateServicesLocked()` 遇到 crashed 组件直接 `continue`，**永远不会再 Bind** |

第 2 种情况是"看着启用了、其实废了"。把同一个设置串再写一遍**不会改变任何状态**——必须让组件从设置串里消失一次，清掉 crashed 标记，随后的写回才会真正触发 `bindServiceAsUser()`。本项目的核心就是这条重绑链路。

## 二、三层守护

```
① DaemonService（前台服务，START_STICKY）
   常驻通知 + ContentObserver 监听 enabled_accessibility_services 与 accessibility_enabled
   + 每 30 秒定时巡检（防 observer 漏事件）
   被系统杀掉后自动重启（新 pid 继续工作）

② BootReceiver（directBootAware）
   LOCKED_BOOT_COMPLETED → 直接 return，不碰任何存储
   BOOT_COMPLETED / USER_UNLOCKED / MY_PACKAGE_REPLACED → isUserUnlocked() 校验后自愈 + 起服务

③ KeepAliveJobService（JobScheduler）
   每 15 分钟兜底巡检，setPersisted(true)，重启后依然有效
   不受 MIUI/HyperOS「禁止后台启动服务」拦截
```

任意一层活着，目标服务都会在数秒（前台服务）到 15 分钟（Job 兜底）内恢复。配套约束：所有配置写在 device-protected storage，direct-boot 阶段读取不抛异常；`startForeground` 失败时降级为 JobScheduler + `stopSelf`，不会留下"没前台化的前台服务"反复被系统杀。

## 三、诊断状态机

巡检不做"缺了就写"，而是**先诊断、后处置**，每种状态对应不同的动作与提示：

| 状态 | 含义 | 处置 | 提示 |
|---|---|---|---|
| `OK` | 已启用且在跑 | 不动 | 无 |
| `NEED_WRITE` | 服务正常，但被系统从设置里抹掉了 | 写回 → 2.5 s 回读校验 | 校验通过才提示一次 |
| `NOT_RUNNING` | 设置在、服务没跑（crashed） | **摘除 → 700 ms → 写回 → 5 s 回读** | 两轮确认（间隔 ≥20 s）后执行；2 分钟冷却；连续 3 次失败静默 10 分钟 |
| `SUPPRESSED` | 多个目标同时掉线 | 本轮不动作 | 疑似系统级抑制（UiAutomation 抓取、无障碍框架重建），逐个摘写会把所有目标一起打断 |
| `SUSPENDED` | 应用被 force-stop（`FLAG_STOPPED`） | 不写、不删 | 界面给「打开该应用」，打开一次即清标记 |
| `GONE_COMPONENT` | 组件已不存在或被 `pm disable` | 不写 | 界面给「从保活列表移除」 |
| `GONE_UNINSTALLED` | 应用已卸载 | **自动从列表剔除**并同步系统设置 | 只提示一次，之后彻底安静 |

判定顺序刻意把"死目标"放在最前（卸载 → 组件失效 → force-stop → 待写回 → 掉线 → 正常），避免为救不回来的目标反复写设置——那正是 toast 刷屏的成因。

## 四、重绑：核心链路

```
诊断 NOT_RUNNING
   ↓  ① pendingRebind 同步 commit() 落盘（补偿凭据，落盘失败就取消本次重绑）
   ↓  ② 从 enabled_accessibility_services 摘掉本次目标（其他服务不动）
   ↓     框架收到"组件消失" → 从 mCrashedServices 移除
   ↓  ③ 700 ms 后按 pendingRebind 写回 + 若总开关被归零则联动恢复 accessibility_enabled
   ↓  ④ 5 秒后回读 getEnabledAccessibilityServiceList() 确认真的 Bind 上
成功 → 通知"已重新拉起" ／ 失败 → 计数 +1，2 分钟冷却重试，3 次后静默 10 分钟
```

设备实测日志（Redmi dali / Android 16 / HyperOS，目标进程被杀）：

```
重绑前 dumpsys accessibility:
  Enabled services: {com.openminis.app/...MinisAccessibilityService}
  Bound services:   {三个其他服务}                 ← 没有目标
  Crashed services: {{com.openminis.app/...MinisAccessibilityService}}

重绑后:
  Minis.MinisA11y: service destroyed → created → connected
  Bound services:   {..., Service[label=Minis 无障碍, ...]}
```

"目标是否真在跑"用 `AccessibilityManager.getEnabledAccessibilityServiceList()` 判断——它只返回已 bind 成功的服务，正好对应"在设置里但没起来"这种拦截场景。

## 五、可靠性设计

保活工具最怕的不是没修好，而是**修的过程中把用户其他的无障碍服务弄丢**。以下约束不可绕过：

| 机制 | 说明 |
|---|---|
| **空写保护** | 唯一写入口默认**拒绝把设置串写成空**；只有重绑流程确认"当前启用的项全部就是本次要摘的目标"时才显式放行，并在通知里说明会短暂关闭全部服务 |
| **读失败即拒写** | 设置串读取抛异常时一律不写。只有 SettingsProvider 正常返回 `null`（设备本无服务）才视为可写空——把"读失败"当成"设备上没有无障碍服务"，一次 Binder 抖动就会清掉 TalkBack 等其他应用的服务 |
| **先落盘再摘** | 摘除前把目标写进 `pendingRebind`（`commit()` 同步落盘），写回成功才清除。进程随时死都有据可查 |
| **四处自愈** | `DaemonService.onCreate`、每次 `check()` 入口、`KeepAliveJobService.onStartJob`、`BootReceiver` 都会把遗留的 `pendingRebind` 幂等补回 |
| **互锁解除** | 最后一个服务被关时系统会把 `accessibility_enabled` 置 0。`NEED_WRITE` 判定优先于 `!a11yOn`，写回后调用 `ensureMasterOn()`，避免"总开关关 → 不写 → 永远关" |
| **按目标隔离** | 退避、冷却、掉线计数、重绑失败数全部以目标 key 为单位；一个坏目标不连坐其他健康服务 |
| **时间化计数** | "连续两轮"按时间判（两次 `NOT_RUNNING` 采样至少间隔 20 s），不数 `check()` 调用次数，避免 `onResume` + 前台 tick 同一秒两次就误摘 |
| **异步生命周期** | 所有 IPC / 设置读写走进程内单线程执行器；`JobService` 等重绑/校验真正结束（最长 8 s 兜底）再 `jobFinished`，防止 WakeLock 提前释放把 700 ms 后的写回冻死 |
| **回调可追踪** | `verify` / `verifyRebind` 防重入、超时可自愈；停止保活时取消校验类回调，但**保留 `finishRebind`**，已摘的目标一定会被补回 |
| **开机宽限** | 开机 8 分钟内不判 `NOT_RUNNING`、不摘写——刚开机各服务还在陆续 Bind |
| **单服务放行** | 运行集合为空时，若设备上只启用了这一个服务，仍允许判掉线（否则单服务场景下重绑永远触发不了）；多服务全空则视为系统抑制 |

## 六、权限模型

管理**别人的**无障碍服务必须持有 `WRITE_SECURE_SETTINGS`。它是 `signature|privileged|development` 级，普通 App 拿不到，三条授予途径任选其一：

| 通道 | 操作 | 需要电脑 |
|---|---|---|
| Shizuku | App 内点「用 Shizuku 激活」→ Shizuku 弹窗允许 | 否 |
| root | App 内点「用 root 激活」→ su 授权 | 否 |
| adb | `adb shell pm grant com.accessibilitymanager android.permission.WRITE_SECURE_SETTINGS` | 是（一次性） |

> **在系统「无障碍设置」里启用本应用，授予的是"本应用自己作为无障碍服务运行"，不等于能管理其他无障碍服务。** 那条路只能读 `enabled_accessibility_services`，写不进去。两个是完全不同的权限。
>
> 授权一次性有效，卸载重装才需要重新授予；界面上的「撤销写设置权限」会同时停掉保活（否则服务会一直写失败）。

## 七、安装与使用

```bash
adb install -r build/keepalive.apk
```

1. 打开 App，点「用 Shizuku 激活」或「用 root 激活」（二选一）。
   通知权限随首次打开自动申请。
2. 勾选要保活的无障碍服务，点「开始保活」。
3. 可选开关：**开机自动启动保活**、**恢复时提示（同一状态只提示一次）**。
4. **MIUI / HyperOS 必须手动允许自启动**（设置 → 应用设置 → 应用管理 → Accessibility Keeper → 自启动），省电策略设为「无限制」。否则系统会拦截 `BOOT_COMPLETED` 起服务（实测日志：`AutoStartManagerService: MIUILOG- Reject service`）。
   App 内「打开系统「自启动」设置」按钮会直接跳转到对应页面。

保活运行中可随时增减勾选（至少保留一个）；要全部取消请点「停止保活」。

## 八、界面（v1.1 重写）

纯代码构建，无布局 XML；配色整套来自莫奈（见第九节），明暗双主题随取色方案生成。

自上而下：

- **Hero 卡**：主色容器渐变 + 环形进度（`RingView` 自绘）。一眼看到 `未激活 / 已停止 / 正在拉起 / 守护中`
  四种状态，环里是 `正常数/目标数`，副标题写明巡检节奏。
- **运行环境卡**四行：`写设置权限` / `Shizuku` / `保活服务` / `目标状态`
  - 「保活服务」读进程内静态标记，服务没起来就是「等待拉起」，不会拿配置冒充运行状态
  - 「目标状态」显示 `全部正常 · N` / `N 个待恢复` / `N 个掉线` / `N 个已停用` / `N 个受抑制` / `N 个服务失效` / `N 个已卸载`，
    细节说明直接铺在卡片里（不再靠 toast 反复弹）
- **需要处理**：仅对 `NOT_RUNNING` / `SUSPENDED` / `SUPPRESSED` / `GONE_COMPONENT` 逐条列卡片，
  左侧色条按状态取语义色，每张卡两个动作：
  - **打开该应用** —— 清掉系统的 `stopped` 标记，进程起来后框架会重新 bind 它的无障碍服务
  - **从保活列表移除** —— 服务确实不存在、不想再保活的目标
- **保活目标**：分组卡片列表，头像色块由包名散列出被主色轻拉的色相，右侧 Material Switch 直接勾选，
  卡片头部显示 `已选 / 总数`
- **激活权限**：`Shizuku 激活` / `root 激活` / `撤销` 三键常驻，已授权时前两个降透明度
- **行为**：`开机自动启动` / `恢复时提示` 开关 + `打开系统「自启动」设置` 跳转
- **底部常驻操作条**：`开始保活` / `停止保活`，不用滚到最底下才能点

工程细节：

- **边到边**：targetSdk 35 在 Android 15 上强制边到边，所以 `setDecorFitsSystemWindows(false)` +
  `OnApplyWindowInsetsListener` 自己吃 `systemBars | displayCutout`，状态栏/导航栏图标随明暗反色；
  29 及以下仍走系统栏染色 + `SYSTEM_UI_FLAG_LIGHT_*`。
- 所有数据（权限、Shizuku、健康诊断、服务枚举）在后台线程一次性取好再刷 UI；`ContentObserver` 800 ms 去抖，
  避免自己的写入回调打成写风暴。

## 九、莫奈取色

三层优先级，全部落在 `Monet.java` / `MonetEngine.java` / `ColorMath.java`（后两个不 import android，可跑 JVM 单测）：

| 优先级 | 条件 | 做法 |
|---|---|---|
| 1 | Android 12+ | 直接读框架色调盘 `android.R.color.system_accent1|2|3_*`、`system_neutral1|2_*`、`system_error_*`（6 组 × 13 档 = 78 个色值）——与系统设置里那套动态取色**完全一致** |
| 2 | Android 8–11 | 壁纸缩到 48×48，逐像素转 OKLCH，丢掉过暗/过亮/近灰，按彩度平方加权投 36 个色相桶，取峰值为种子色 |
| 3 | 壁纸读不到 / 用户手选 | 内置 8 色固定色板（竹青、青瓷、靛蓝、藤紫、玫瑰、琥珀、雾蓝、赤陶） |

- **色调盘 → 语义色**：按 Material 3 角色表映射（primary 40/80、容器 90/30、surface 98/6、容器层 100…90 / 4…22、
  outline 50/60…），系统只给 13 档，缺的档（98/96/94/17/22）在 OKLab 里插值补齐。
- **种子色 → 色调盘**（旧版本路径）：OKLCH 生成 6 组调色板（primary 彩度 0.145、secondary 0.062、tertiary 色相 +60°、
  neutral 0.010/0.024、error 固定 29.5°），每档单独做色域二分收敛；tone ≥ 85 的档位额外收彩度，
  避免浅色主题的 `primaryContainer` 荧光（这正是系统 HCT 曲线的做法）。
- **状态色**（正常/提醒/故障）不是硬编码绿黄红，而是取语义色相后被主色轻拉 18%，与主题同调。
- 取色结果进程内缓存，壁纸种子同时落 Prefs，第二次启动不再解码壁纸；通知栏图标也用 `Notification.setColor(primary)` 跟上主色。
- 配色面板（右上「配色」）：自动 / 8 色板 + `跟随系统 / 浅色 / 深色`，改完 `recreate()` 即时生效。

对比度在 JVM 上做过校验（正文 16:1、次级 8.9:1、主按钮 6.1:1、Hero 13.4:1，暗色对应值同样达标）。

### 实机踩到的三个坑（Redmi dali / Android 16 / HyperOS，均已修）

| 现象 | 根因 | 处理 |
|---|---|---|
| 浅色主题整屏变黑（`surface` 取到 `#000000`） | 框架约定 `system_neutral1_0`=黑、`_1000`=白，这台机器**反着给**；而且 13 档间距也不是文档的 0/1/5/10/20… 而是接近 0/10/20/… | `Palettes.Ramp` 按亮度归一成「暗→亮」，并用每档**实测 L*** 当插值坐标，不依赖档位编号 |
| 深色模式下配色弹窗仍是白底 | `AlertDialog.Builder(Context)` 会按 Activity 主题里的 `alertDialogTheme` 重新解析主题，把传入的深色 wrapper 顶掉（两参构造也压不住 OEM 主题） | 改成自绘底部抽屉：背景/标题/按钮颜色全部来自 `Scheme`，不再依赖系统 dialog 主题 |
| 启动即崩：`NullPointerException ... PhoneWindow.getInsetsController()` | `setContentView` 之前 decor 还没建，`getInsetsController()` 直接 NPE | 先 `setContentView`，再 `setupWindow()`；并给取 controller 加了兜底 |

## 十、构建

需要 JDK 17 或更高（实测 17 / 21 均可；优先读 `JAVA_HOME`，其次 `java_home` 或 `PATH` 中的 `javac`）与 Android SDK（`ANDROID_SDK_ROOT` 或 `ANDROID_HOME`，自动探测常见默认目录，需含 `platforms/android-35` + `build-tools/36.0.0`）：

```bash
./build.sh            # 产出 build/keepalive.apk
./build.sh install    # 构建并 adb install -r
```

流程：`aapt2 compile` → `aapt2 link` → `javac` → `d8` → `zip` → `zipalign` → `apksigner`。

- 脚本先做工具链校验（javac / android.jar / aapt2 / d8 / zipalign / apksigner），缺哪项就报哪项。
- 全程在 `build.tmp/` 中进行，**全部成功后才原子替换 `build/`**，任何一步失败都不会破坏上一版产物。
- 签名口令：`KS_PASS=... ./build.sh`，或写入 `keystore.pass`（不入库），默认 `android`。
- `build/`、`*.apk`、`*.jks` 均不入库。换机器重新构建会生成本地新 key，此时 `adb install -r` 会因签名不一致失败，需先 `adb uninstall com.accessibilitymanager`（注意：卸载会清掉授权与保活配置）。

## 十一、可调参数

集中声明在 `KeepAlive.java` / `Health.java` / `DaemonService.java` / `Scheduler.java` 顶部常量区：

| 参数 | 值 | 含义 |
|---|---|---|
| `TICK_MS` | 30 s | 前台服务巡检间隔 |
| `OBSERVE_DEBOUNCE_MS` | 800 ms | 设置变化去抖 |
| `PERIOD_MS` (Scheduler) | 15 min | JobScheduler 兜底周期 |
| `VERIFY_DELAY_MS` | 2.5 s | 写回后回读校验延迟 |
| `REBIND_OFF_MS` | 700 ms | 摘除到写回的间隔 |
| `REBIND_VERIFY_MS` | 5 s | 重绑后回读校验延迟 |
| `REBIND_COOLDOWN_MS` | 2 min | 同一目标重绑冷却 |
| `REBIND_LIMIT` / `REBIND_BACKOFF_MS` | 3 次 / 10 min | 连续重绑失败后静默时长 |
| `REVERT_LIMIT` / `BACKOFF_MS` | 3 次 / 5 min | 写回被系统撤回后的暂停时长 |
| `STABLE_MS` | 10 min | 稳定运行多久后重置撤回计数 |
| `NOT_RUNNING_ROUNDS` / `..._GAP_MS` | 2 轮 / 20 s | 掉线判定所需的两轮采样间隔 |
| `BOOT_GRACE_MS` | 8 min | 开机后不判掉线的宽限期 |
| `TOAST_GAP_MS` | 15 s | 提示最小间隔 |
| `JOB_ASYNC_GUARD_MS` | 8 s | Job 等待异步动作的兜底上限 |

## 十二、文件结构

```
.
├── AndroidManifest.xml
├── build.sh                      # 手工构建脚本，./build.sh install 可直接装机
├── keystore.jks                  # 本机签名库（不入库，缺失时脚本自动生成）
├── libs/shizuku-*.jar            # Shizuku API（可选授权通道）
├── res/
│   ├── mipmap-anydpi-v26/ic_launcher.xml    # 自适应图标
│   ├── drawable/ic_launcher_foreground.png  # 前景（∞ 符号）
│   ├── mipmap-*/ic_launcher.png             # 各密度
│   ├── values/{strings,colors,themes}.xml   # 启动窗口底色 + Theme.Keeper
│   └── values-night/{colors,themes}.xml     # 深色冷启动底色
└── src/com/accessibilitymanager/
    ├── MainActivity.java         # 界面（纯代码构建，无布局 XML）
    ├── Ui.java                   # 视图工具：圆角/涟漪/卡片/文字层级/尺寸
    ├── RingView.java             # Hero 环形进度（Canvas 自绘 + 动画）
    ├── Monet.java                # 取色入口：系统色调盘 / 壁纸取色 / 缓存
    ├── MonetEngine.java          # 色调盘 + M3 角色映射（纯计算，可 JVM 单测）
    ├── ColorMath.java            # sRGB/OKLab/OKLCH、tone 生成、色域收敛、对比度
    ├── DaemonService.java        # 前台服务 + ContentObserver + 常驻通知
    ├── BootReceiver.java         # 开机 / 解锁 / 重装广播
    ├── KeepAliveJobService.java  # JobScheduler 兜底，等异步完成再 jobFinished
    ├── Scheduler.java            # job 注册/取消（先查 getPendingJob，避免周期被无限推迟）
    ├── KeepAlive.java            # 状态机：诊断 → 写回/重绑/退避，提示去重，自愈
    ├── Health.java               # 健康诊断：卸载/失效/停用/掉线/正常，只判定不动作
    ├── A11y.java                 # 服务枚举 + 唯一写入口（读失败拒写、空写白名单）
    └── Prefs.java                # device-protected storage（含 pendingRebind 补偿凭据、外观设置）
```

## 十三、实测记录（Redmi dali / Android 16 / HyperOS）

| 场景 | 结果 |
|---|---|
| 启动服务 | 前台常驻 `isForeground=true`，通知正常 |
| 系统关闭目标服务 | 3 秒内自动恢复 |
| 杀进程 | `START_STICKY` 自动重启（新 pid），保活继续生效 |
| 开机广播 | MIUI 自启动白名单开启后成功拉起 |
| JobScheduler 兜底 | `Running job [FORCED]` → 4 秒内恢复 |
| 目标 a11y 进程被杀（crashed） | 自动摘写重绑，`service destroyed → created → connected`，回到 `Bound services`，无需手动杀进程或重开目标 |
| 目标被卸载 | 一次巡检内移出列表并同步系统设置，只提示一次 |
| 应用被 force-stop | 判 `SUSPENDED`，不误删不误写；打开一次应用后自动恢复 |
| 只设省电无限制、不开自启动 | 可行：a11y 的 bind 由 `system_server`（`uid 1000`）发起，不受第三方链式启动门禁 |
| 长跑崩溃 | 0 次 |

v1.1 界面 + 莫奈取色实机验证（同上设备）：

| 场景 | 结果 |
|---|---|
| Android 12+ 读系统色调盘 | 读到壁纸主色（`#397F9E` 蓝），Hero/按钮/通知图标全部跟随 |
| 浅色 / 深色 | 两套都渲染正确（`surface` `#F8F9FD` / `#06090A`，卡片 `#FFFFFF` / `#171C1F`） |
| 边到边 insets | 状态栏/手势条内边距正确，图标随明暗反色 |
| 配色面板 | 自动取色 / 8 色板 / 跟随系统·浅色·深色 切换即时生效（`recreate()`） |
| 通知栏染色 | `Notification.setColor(primary)` 生效（`color=0xff14721f`） |
