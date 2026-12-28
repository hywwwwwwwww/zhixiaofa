# 职小法 · 职场新人智能法律助手

Web 应用开发实践课程设计项目：HTML / CSS / jQuery / Bootstrap + Java 原生 Servlet + JDBC + MySQL。

## 一、环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17 及以上 | `pom.xml` 中 `maven.compiler.release=17`，已在 JDK 21 上验证 |
| Maven | 3.8 及以上 | 首次构建需联网下载依赖（Tomcat 7 插件等） |
| MySQL | 8.0 | 默认连接 `127.0.0.1:3306` |

## 二、快速开始（3 步）

### 1. 初始化数据库

`schema.sql` 会**先删除同名库再重建**，请确认本机没有重要的同名 `zhixiaofa` 库：

```bash
mysql -u root -p --default-character-set=utf8mb4 < sql/schema.sql
mysql -u root -p --default-character-set=utf8mb4 zhixiaofa < sql/data.sql
```

导入后共 16 张表 + 1 个视图（`v_user_stats`），其中 `law_article` 含 22 部法规共 1047 条完整正文（0 条空正文），`sys_user` 含 13 个账号（1 个管理员 + 12 个普通用户）；`operation_log` 与 `email_verify_code` 为运行时表，导入后为空。

### 2. 配置本机数据库账号密码

仓库里的 `src/main/resources/db.properties` 只放占位值（`jdbc.password` 为空）。本机账号密码写到 `config/db.properties`（该文件已被 `.gitignore` 忽略，优先级高于 classpath 默认值，改完只需重启应用）：

```bash
cp config/db.properties.example config/db.properties
# 然后编辑 config/db.properties：
# jdbc.username=root
# jdbc.password=你的密码
```

也可以用 JVM 参数临时覆盖（优先级最高）：`-Djdbc.username=root -Djdbc.password=你的密码`。

### 3. 启动

```bash
mvn tomcat7:run
```

看到 `Starting ProtocolHandler ["http-bio-8080"]` 后访问：

- 用户端：http://localhost:8080/zhixiaofa/
- 管理后台：http://localhost:8080/zhixiaofa/admin/

### 4. 方式二：打包 WAR 部署（可选）

需要部署到独立 Tomcat 时，先打包再拷贝：

```bash
# 1) 仍先执行上面第 1~2 步初始化数据库并配置 config/db.properties
mvn -DskipTests package
# 2) 生成的 target/zhixiaofa.war 拷进 Tomcat 9 的 webapps 目录
cp target/zhixiaofa.war $CATALINA_HOME/webapps/
# 3) 启动 Tomcat
$CATALINA_HOME/bin/startup.sh      # Windows: startup.bat
# 4) 访问 http://localhost:8080/zhixiaofa/
```

数据库密码与本机不同时，不用重新打包，启动 Tomcat 时加 JVM 参数即可覆盖：`-Djdbc.username=root -Djdbc.password=你的密码`。

## 三、演示账号

| 角色 | 账号 | 密码 |
|---|---|---|
| 管理员 | admin | admin123 |
| 普通用户 | zhangsan | 123456 |

`data.sql` 中演示账号（zhangsan 等）明文密码为 `123456`，管理员 `admin` 为 `admin123`。

## 四、可选配置

- **AI 问答 / 文书生成**：复制 `config/ai.properties.example` 为 `config/ai.properties`，填写 `ai.apiKey` 后重启即可启用（该文件优先级高于 classpath 里的默认配置，且含密钥，不要提交到公开仓库）。
- **邮箱验证码**：参考 `config/mail.properties.example` 配置 SMTP；不配置时注册走普通校验流程。

## 五、运行测试

```bash
mvn test
```

共 241 个用例（含 Service 层单元测试、DAO 测试等）。注意：若本机开启了 AI（`ai.enabled=true` 且已填 key），`DocServiceImplExtraTest.generateWithEmptyParams` 会因模型自动填充占位符而失败，属环境差异；关闭 AI（把 `config/ai.properties` 挪走）后全部通过。

## 六、目录结构

```
zhixiaofa/
├── pom.xml                     Maven 配置（tomcat7 插件端口 8080、路径 /zhixiaofa）
├── config/                     ai.properties.example / mail.properties.example / db.properties.example
├── sql/
│   ├── schema.sql              建库建表（16 张表 + 1 个视图）
│   ├── data.sql                业务基线数据 + 1047 条法条全文（不含操作日志/验证码）
│   └── migration-*.sql         历史迁移脚本（新环境无需执行）
├── src/main/java/              后端代码（Servlet / Service / DAO / Filter / Listener）
├── src/main/resources/         db.properties、logback.xml、ai.properties 默认配置
├── src/main/webapp/            前端页面、CSS/JS、vendor 第三方库
├── src/test/java/              单元测试
├── docs/                       各阶段文档（Markdown）+ 截图
└── tools/                      文档生成、截图、压测、法条导入等辅助脚本
```

## 七、常见问题

| 问题 | 处理 |
|---|---|
| 8080 端口被占用 | 修改 `pom.xml` 中 `tomcat7-maven-plugin` 的 `<port>` |
| 登录报数据库连接失败 | 检查 MySQL 是否启动、`db.properties` 的账号密码是否正确 |
| 首次 `mvn tomcat7:run` 很慢 | 首次需下载插件与依赖；之后离线可用 `mvn -o tomcat7:run` |
| 页面中文乱码 | 数据库连接串需带 `characterEncoding=utf8`（已默认配置），导入 SQL 时加 `--default-character-set=utf8mb4` |
| 法条正文为空 | 本包 `data.sql` 已含 1047 条完整正文，重新导入 `data.sql` 即可 |

## 八、关于法条同步

法律库数据来源：
- `sql/data.sql`：当前业务基线数据，含 22 部职场新人核心法规、1047 条完整正文（0 条空正文）；
- 管理后台「法律管理 → 立即同步」：按「劳动相关法规」对官网（flk.npc.gov.cn）做**镜像同步**：
  用一组劳动关键词检索（官网接口为模糊检索，会全文召回，故再按**标题**包含劳动相关词做二次过滤），
  且只收录中央层面分类（法律 / 行政法规 / 监察法规 / 司法解释，排除地方法规与修改废止决定），
  再按「**职场新人法规白名单**」（22 部，`LawSyncService.NEWBIE_LAWS`）筛选出目标集合：
  初筛劳动相关 48 部存档于 `backup/law_labor_targets.json`，最终只同步白名单 22 部（见下）；
  其余 26 部（历史/特定人群/冷门批复等）已从库移除，备份在 `law_article_bak_newbie`；
  - 官网有、库里没有 → 抓官网目录树写入**条号/章节骨架**（正文为空，官网匿名接口不提供正文；官网无目录树的行政法规/司法解释不入库，只在结果里计数）；
  - 官网查不到、库里有 → **整部删除**（删除前自动整表备份 `law_article_bak_sync`；被 `qa_reference` 引用的法规跳过保留并在结果里说明）。**仅管理端手动「立即同步」执行删除；每日 03:00 定时同步只做新增/补齐、不执行删除**（删除清单会在结果里列出，待管理员确认后手动执行）；
  - 两边都有 → 保持现状（正文、标题、分类、序号都不动）；
  - 安全阀：发现阶段任一检索失败、目标集合不足 10 部或缺核心法律、备份失败 → 中止且不改任何数据。

**劳动相关法规全文补全**（`tools/` 下两个脚本，2026-12-22 已执行）：
- `python tools/fetch-law-full.py --targets backup/law_labor_targets.json --out backup/law_fetch_all.json`
  —— 按 `bbbs` 直连 48 部劳动相关法规详情页，从官网阅读器（`flkofd.npc.gov.cn/reader/text`）逐页提取全文，按「第X条」切分，并捕获施行日期；
- `python tools/apply-law-full.py --result backup/law_fetch_all.json --noart backup/law_fetch_noart.json --apply`
  —— 已有法规补空正文（如《职业病防治法》88 条骨架）、无目录树法规按条入库（22 部 544 条）、
  无条文的批复/决议按「全文」单条入库（12 部）；写前整表备份 `law_article_bak_fulltext`；
- 当前库内：**22 部职场新人核心法规、1047 条、0 条空正文**（法律 7 + 行政法规 12 + 现行司法解释 3：
  劳动法、劳动合同法、社会保险法、劳动争议调解仲裁法、就业促进法、工会法、职业病防治法、劳动合同法实施条例、
  保障农民工工资支付条例、职工带薪年休假条例、女职工劳动保护特别规定、工伤保险条例、失业保险条例、
  社会保险费征缴暂行条例、社会保险经办条例、劳动保障监察条例、国务院关于职工工作时间的规定、
  全国年节及纪念日放假办法、关于工资总额组成的规定、劳动争议司法解释一/二、工伤保险行政案件规定）；
  官网全文缓存 `backup/law_fetch_result.json` 保留 48 部（含被剔除的 26 部，供追溯），原 13 部版备份在 `backup/law_fetch_result_13.json`。

**同步后的空正文自动补全**：若同步新建了正文为空的条文（例如某条被删除后又从官网目录重建、或引入新法规），
同步收尾会自动读取官网全文缓存 `backup/law_fetch_result.json`（由 `tools/fetch-law-full.py` 从官网阅读器逐页提取，
当前缓存含 48 部法规全文，覆盖 22 部新人法规）回填 `content`：
- 只补空正文，已有正文一律不动；补前整表备份到 `law_article_bak_autofill`；
- 同步状态接口会多返回 `lastFillResult`（如「正文补全：发现 1 条空正文，已从官网全文缓存回填 1 条」），
  管理端状态栏与完成提示会一并显示；
- 也可手动触发：管理员 `POST /api/law-articles/fill-content`，或命令行
  `python tools/fetch-law-full.py --use-cache backup/law_fetch_result.json --apply`；
- 缓存文件缺失时自动跳过，不影响同步本身；每日 03:00 的定时同步同样走这套补全逻辑。
