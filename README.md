# Accessibility Keeper

Android 无障碍服务保活工具。**被系统关掉/杀掉的第三方无障碍服务（如李跳跳、Minis 无障碍、MacroDroid 等），在数秒内自动恢复。**

- 包名 `com.accessibilitymanager` · 版本 `1.2.0` (versionCode 120) · minSdk 26 / targetSdk 35
- 界面基于官方 MDC-Android（Material 3 / Material You），支持 Android 12+ `DynamicColors` 动态取色、日夜模式切换与 `EdgeToEdge` 沉浸式适配
- 产物：`build/keepalive.apk`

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
| Shizuku | App 内点「Shizuku 激活」→ Shizuku 弹窗允许 | 否 |
| root | App 内点「root 激活」→ su 授权 | 否 |
| adb | `adb shell pm grant com.accessibilitymanager android.permission.WRITE_SECURE_SETTINGS` | 是（一次性） |

> **在系统「无障碍设置」里启用本应用，授予的是"本应用自己作为无障碍服务运行"，不等于能管理其他无障碍服务。** 那条路只能读 `enabled_accessibility_services`，写不进去。两个是完全不同的权限。
>
> 授权一次性有效，卸载重装才需要重新授予；界面上的「撤销」会同时停掉保活（否则服务会一直写失败）。

## 七、安装与使用

```bash
adb install -r build/keepalive.apk
```

1. 打开 App，点「Shizuku 激活」或「root 激活」（二选一）。通知权限随首次打开自动申请。
2. 勾选要保活的无障碍服务，点底部「开始保活」。
3. 可选开关：**开机自动启动**、**恢复时提示（同一状态只提示一次）**；右上角菜单可切换跟随系统 / 浅色 / 深色外观。
4. **MIUI / HyperOS 必须手动允许自启动**（设置 → 应用设置 → 应用管理 → Accessibility Keeper → 自启动），省电策略设为「无限制」。否则系统会拦截 `BOOT_COMPLETED` 起服务（实测日志：`AutoStartManagerService: MIUILOG- Reject service`）。
   App 内「打开系统「自启动」设置」会直接跳转到对应页面。

保活运行中可随时增减勾选（至少保留一个）；要全部取消请点「停止保活」。

## 八、构建

需要 JDK 17+、Android SDK（`ANDROID_SDK_ROOT` 或 `ANDROID_HOME`）以及 Gradle 8.x：

```bash
./build.sh            # 产出签名后的 build/keepalive.apk
./build.sh install    # 构建并 adb install -r
```

- 脚本会自动探测 SDK / JDK 与本地 Gradle，缺失 `keystore.jks` 时自动生成签名库。
- 签名口令：`KS_PASS=... ./build.sh`，或写入 `keystore.pass`（不入库），默认 `android`。
- `build/`、`.gradle/`、`*.apk`、`*.jks` 均不入库。换机器重新构建会生成本地新 key，此时 `adb install -r` 会因签名不一致失败，需先 `adb uninstall com.accessibilitymanager`（注意：卸载会清掉授权与保活配置）。

## 九、可调参数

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

## 十、文件结构

```
.
├── AndroidManifest.xml
├── build.gradle / settings.gradle / gradle.properties
├── build.sh                      # Gradle 构建脚本，./build.sh install 可直接装机
├── keystore.jks                  # 本机签名库（不入库，缺失时脚本自动生成）
├── libs/shizuku-*.jar            # Shizuku API（可选授权通道）
├── res/
│   ├── layout/                   # Material 3 主界面与列表/问题卡片布局
│   ├── menu/                     # 顶部工具栏外观切换菜单
│   ├── drawable/                 # 启动图标前景与矢量/形状资源
│   ├── mipmap-*/                 # 各密度自适应启动图标
│   └── values/                   # Theme.Keeper (Material3.DayNight) 与文案资源
└── src/com/accessibilitymanager/
    ├── KeeperApp.java            # Application 入口：日夜模式与 DynamicColors 初始化
    ├── MainActivity.java         # 主界面：状态展示、目标勾选、授权与外观切换
    ├── RingView.java             # Hero 环形进度（Canvas 自绘 + 动画）
    ├── DaemonService.java        # 前台服务 + ContentObserver + 常驻通知
    ├── BootReceiver.java         # 开机 / 解锁 / 重装广播
    ├── KeepAliveJobService.java  # JobScheduler 兜底，等异步完成再 jobFinished
    ├── Scheduler.java            # job 注册/取消（先查 getPendingJob，避免周期被无限推迟）
    ├── KeepAlive.java            # 状态机：诊断 → 写回/重绑/退避，提示去重，自愈
    ├── Health.java               # 健康诊断：卸载/失效/停用/掉线/正常，只判定不动作
    ├── A11y.java                 # 服务枚举 + 唯一写入口（读失败拒写、空写白名单）
    ├── Prefs.java                # device-protected storage（含 pendingRebind 补偿凭据）
    └── Monet.java / MonetEngine.java / ColorMath.java  # 通知栏取色与日夜状态辅助
```

## 十一、实测记录（Redmi dali / Android 16 / HyperOS）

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
