# 微信选座助手

面向「我去图书馆」微信座位图的当日选座助手。使用你在微信中已经登录的账号，点击座位图的「刷新」和「确认选座」。启动后只识别当前屏幕范围内的白色可选座位。

[下载 Windows 和 Android 版](https://github.com/sunzhejian/wechat-seat-assistant/releases)

## Windows

解压后打开 `WechatSeatAssistant.exe`。在电脑微信的自习室列表按 **F8**，助手会检查当前可见房间的余位。没有余位时，会回到首页再进入「选座」刷新列表。列表模式默认每秒开始一轮，可以在助手里调整间隔。发现余位后会立即进入对应座位图，先检查首屏；没有空位时自动拖动座位图，检查下方座位。查过仍没有找到空位时，会返回列表继续等座。

也可以在具体自习室的座位图按 **F8**，只等该房间。助手默认只预选，可以勾选自动确认。在座位图的「手动」模式下，等待期间再按 **F8** 可刷新一次。整个过程保持微信在前台，按 **F10** 停止。

### QQ 邮箱提醒

在电脑版点「QQ 邮箱提醒」，填写 QQ 邮箱和 SMTP 授权码。勾选「预约成功后自动发送邮件」并保存。可先点「发送测试邮件」验证连通性，该操作不涉及选座。

微信明确确认预约成功后，助手用 QQ 邮箱给自己发送房间和座号。签到截止时间以微信为准。授权码由 Windows 当前账户加密保存在本机，换 Windows 账户或电脑后需要重新录入。

## Android

支持 Android 11 或更新版本。安装 APK 后，在应用中打开系统无障碍设置，手动启用「微信选座助手」。在微信自习室列表点「开始等空位」，助手会用底部「首页 → 选座」刷新当前分组中可见的自习室；发现可选余位后，会进对应座位图。也可先进入某间自习室的当日座位图，再点「开始选座」。默认只预选，自动确认可在应用设置里开启。「停止」或切离微信会结束等待。

手机版依赖微信向无障碍服务公开座位和按钮，以及系统允许读取座位画面。如果没有悬浮按钮，回到助手点「检测微信选座页面」，再切回微信打开自习室列表或座位图。检查结果会显示在微信顶部，也可以返回助手查看。小屏可以先调整座位图可见范围。

## 优先安静位置

手机和电脑会从座位图识别蓝色实心入口图标，将相邻入口格合并，并避开入口正对的行、列。没有识别到某一侧的入口时，可以手动补充该侧门位。座位图没有标方位时，按图上为北、图右为东。北门和东门同时存在时优先考虑西南区域。换自习室时请按新场馆调整手动补充项。

至少有 3 个可见空位时才排序。助手根据座位组的间隙估计通道位置，并把桌面等蓝色设施挡住的间隙排除在外。识别范围是当前可见座位图，可以先缩小地图，把入口和座位区一起放进画面。只有 1–2 个空位时，按原顺序快速选座。

## 预约和签到

- 微信显示「预约成功」或进入对应座位的签到页时，助手结束本轮。页面明确提示座位被占时，可继续等候其他空位。
- 如果出现验证码、冷却期、限频或结果不明确，助手停止自动提交，由读者在微信核对。
- 东农图书馆要求预选成功后按规定时间到馆签到。有实际到馆计划时再开启自动确认。若无法到馆，应从微信首页及时取消，并在使用记录核对该次预约的最终状态。东农页面规则显示退座 5 分钟后可再次选座。 [东农图书馆签到说明](https://www.neau.edu.cn/info/1057/27933.htm)

两个客户端在本机读取当前座位画面和控件。Android 无障碍服务限定微信包名，应用没有联网权限。项目独立维护，与微信、学校及预约平台无隶属关系。

## 从源码构建

Windows 使用 Python 3.13 x64。在仓库根目录运行：

```powershell
python -m pip install -r requirements-windows.txt
python "微信选座助手/选座助手.pyw"
python -m pip install PyInstaller==6.16.0
python -m PyInstaller --onefile --windowed --name WechatSeatAssistant --hidden-import tkinter --hidden-import tkinter.ttk --hidden-import _tkinter --collect-submodules uiautomation --hidden-import comtypes.gen.UIAutomationClient "微信选座助手/选座助手.pyw"
```

打包前可运行 `python -m tkinter` 确认 Tk 可用。如果 Python 的 Tcl/Tk 位于自定义路径，设置 `TCL_LIBRARY` 和 `TK_LIBRARY` 指向相应的库目录后再打包。

Android 使用 JDK 17、Android SDK 35 和 Gradle 8.9。在 Windows 上将仓库放在路径不含非 ASCII 字符的位置，设置 `ANDROID_HOME` 后运行：

```text
gradle -p android :app:assembleDebug :app:lintRelease
```

Debug APK 位于 `android/app/build/outputs/apk/debug/`。正式 APK 从 Release 下载，使用项目维护者的 Android 签名。
