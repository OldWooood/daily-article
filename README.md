# 每日一文

每天一篇好文章，读完换一篇。极简阅读 App：全屏只有正文，读到文末才有一个按钮。

| 浅色 | 深色 |
|---|---|
| ![](docs/screenshot-light.png) | ![](docs/screenshot-dark.png) |

## 功能

- **每天一篇**：同一天打开永远是同一篇
- **随机换文**：读到文末点「读完了，随机一篇」；换文时老文章保留可读，顶部只露细进度条
- **离线可读**：每日文章与上次在读自动缓存，全链失败也有兜底，永不白屏
- **返回键退出只清阅读进度**：文章保留，下次从顶部开始；划掉后台则恢复原位置
- 右侧阅读进度条（长度恒定不跳变），正文长按可复制，文末可分享全文、看近 30 天历史缓存
- 深色 / 浅色跟随系统（Android 12+ 动态取色），字号跟随系统

## 数据源

独立域名故障转移，首个成功者胜出；抓到页面但正文为空也算失败，自动降级。
主源按天轮换（`dayOfYear % 源数`），随机换文时随机挑主源，整条链都会走完：

| 源 | 内容 |
|---|---|
| chinawriter.com.cn | 中国作家网·新作品（中国作协官方） |
| dushu.com | 读书网·每日一读（散文主源） |
| sanwenwang.com | 散文网（散文 / 随笔 / 杂文） |
| duwenzhang.com | 短文学（GBK 编码自适应解码） |
| v3.wufazhuce.com:8000 | ONE·一个（官方 JSON） |
| news-at.zhihu.com | 知乎日报（公开 JSON） |
| gushiwen.cn | 古诗文（每日一诗） |
| 60s.viki.moe | 每日 60 秒简报 |
| v1.hitokoto.cn | 一言短句（最终保底） |

## 构建

环境：Android Studio、JDK 17+、minSdk 26、compileSdk/targetSdk 37。

```bash
./gradlew :app:assembleDebug       # 打包
./gradlew :app:testDebugUnitTest   # 单测（数据源链 / 进度条计算）
```

release 签名通过根目录 `key.properties` 配置（已 gitignore，不入库，需自配，参见 `app/build.gradle.kts`）。

## 结构

```
app/src/main/java/com/deatrg/dailyarticle/
├── MainActivity.kt          # 入口 + 动态取色主题（OkHttp 缓存安装在 App 里）
├── DailyArticleApp.kt       # Application：装 OkHttp 磁盘缓存 + Coil 共用同一 client
├── DailyScreen.kt           # Compose 阅读页（进度条 / 全文选择 / 返回键）
├── ArticleViewModel.kt      # 状态机 + 缓存策略调用
├── di/
│   └── AppModule.kt         # 手动 DI：仓库 / 数据源链 / 应用级作用域
├── data/
│   ├── Models.kt            # Block / Article
│   ├── Http.kt              # OkHttp 封装（连接池、磁盘缓存、编码自适应）
│   ├── ArticleSource.kt     # 数据源接口 + 按天轮换的故障转移链
│   ├── ArticleException.kt  # 领域异常
│   ├── ArticleRepository.kt # 缓存策略 + 数据源链封装
│   ├── ArticleStore.kt      # SQLite 文章缓存 + SharedPreferences 阅读位置
│   ├── db/
│   │   └── ArticleDbHelper.kt
│   ├── ChinawriterSource.kt # 中国作家网
│   ├── DushuSource.kt       # 读书网
│   ├── SanwenwangSource.kt  # 散文网
│   ├── DuwenzhangSource.kt  # 短文学
│   ├── OneSource.kt         # ONE·一个
│   ├── ZhihuSource.kt       # 知乎日报
│   ├── GushiwenSource.kt    # 古诗文
│   ├── SeventySecondsSource.kt  # 60 秒简报
│   └── HitokotoSource.kt    # 一言
└── ui/
    ├── ArticleBody.kt               # 正文列表 + 随机按钮 + 分享
    ├── HistoryScreen.kt             # 历史记录（近 30 天缓存列表）
    ├── ReadingProgressIndicator.kt  # 右侧进度条（像素口径）
    └── SaveScrollPosition.kt        # 阅读位置防抖落盘
```

## 实现要点

- 加新源 = 加一个 `ArticleSource` 实现类 + 在 `AppModule` 注册，不改 ViewModel。
- 散文网、古诗文、中国作家网必须用桌面 UA：移动 UA 会被 302 到移动站 / 只回占位页（真机实测）。
- 每日取 `dayOfYear % 池大小`，保证同一天稳定同一篇文章；主源按天轮换，避免链首垄断。
- 阅读位置只存 SharedPreferences（DB 只缓存文章），冷启动恢复上次位置；返回键退出清位置。
- 取消不会被当成源失败：`CancellationException` 直接向上抛，换文后旧请求链立即停下。
- 数据源链有 60 秒总超时：到点取消全部在途请求走缓存兜底，不会无限 Loading；列表池带 10 分钟缓存，连续换文不重拉列表页。
- 旋转屏幕/切换深色不会丢阅读位置：列表状态可保存恢复，冷启动再叠加 SP 保存位置。

## License

MIT，见 [LICENSE](LICENSE)。
