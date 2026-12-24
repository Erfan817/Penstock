# M0 工程说明与当前交付边界

> 状态为本地及远程基线已验证，版本 v0.2，更新于 2026-12-24。关联 M0、NFR-1、NFR-8 和 FR-7。最终验收结果见本文 §4。

## 1. 本次交付

- Java 21、Spring Boot 4.2.1、Maven 3.9.16 和官方 Maven Wrapper 3.3.4，Wrapper 校验发行包 SHA-256。
- 七个后端 Maven 模块，基础包名使用 `io.penstock.<module>`。模块间依赖遵循 ADR-0001。
- `penstock-common` 只包含 JDK、JSpecify 与已发布错误码契约。Canonical IR 与 SPI 将随第一条业务链路按需加入。
- `penstock-bootstrap` 提供 WebFlux / Reactor Netty 入口、结构化日志、优雅停机、健康探针与独立管理监听的 Prometheus。
- 默认拒绝尚未实现的业务路径，关闭 Basic、表单登录和登出入口，不创建默认用户。CSRF 防护保留。
- JUnit 5、AssertJ、WebTestClient、ArchUnit、JaCoCo，以及测试中的 PARANOID Netty 泄漏检测。
- 本地 PostgreSQL 16 + pgvector 与 Redis 7 编排，服务端口仅绑定回环地址，PostgreSQL 密码由环境注入。
- GitHub Actions 配置包含 Linux / Windows 构建、覆盖率、CycloneDX SBOM、Gitleaks 密钥扫描与 Trivy 漏洞扫描。

M0 未实现模型调用、协议转换、Virtual Key、路由、额度账务、数据库迁移、配置热更新和控制台。当前空模块只建立目录与构建边界。readiness 表示应用进程就绪，业务依赖就绪检查将随 MVP 引入。

## 2. 构建与启动

JDK 必须为 21，Maven Enforcer 检查此基线。首次构建需联网解析公开依赖。

```bash
./mvnw clean verify
java -jar penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar
```

PowerShell 使用 `./mvnw.cmd clean verify`。无需全局 Maven。`clean verify` 覆盖根项目及七个子模块。

```bash
curl http://127.0.0.1:9090/actuator/health
curl http://127.0.0.1:9090/actuator/health/liveness
curl http://127.0.0.1:9090/actuator/health/readiness
curl http://127.0.0.1:9090/actuator/prometheus
```

前三个请求应返回 HTTP 200 和 `status=UP`。根健康响应还可能带标准 `groups` 列表，不暴露 `components` 或 `details`。Prometheus 包含 JVM 和 HTTP 指标。

业务监听默认为 `127.0.0.1:8080`，管理监听默认为 `127.0.0.1:9090`。默认监听地址与网络隔离要求见 `06-deployment-operations.md` §3.5。

M0 支持直接启动打包 JAR。开发期若使用 `spring-boot:run`，需先运行 `./mvnw install -DskipTests` 安装兄弟模块，然后执行 `./mvnw -pl penstock-bootstrap spring-boot:run`。

## 3. 测试与依赖管理

### 3.1 测试输出

- `penstock-common/target/surefire-reports/` 保存错误码契约测试结果。
- `penstock-bootstrap/target/surefire-reports/` 保存 HTTP 冒烟和架构测试结果。
- 含可执行代码模块的 `target/site/jacoco/` 保存覆盖率报告，行覆盖率门槛为 80%。启动 `main` 方法从覆盖率门槛中排除，实际打包启动需单独验证。
- `target/bom.json` 保存聚合 CycloneDX SBOM，不包含测试依赖。

M0 的空业务模块没有执行数据，JaCoCo 会跳过这些模块。测试通过回环地址连接服务，但不独立证明操作系统监听地址只绑定回环，当前边界由 `application.yml` 默认值和部署网络配置保证。协议分支门槛、数据库集成和流式故障测试将在相应业务实现加入时启用。ArchUnit 主要检查静态依赖及常见直接阻塞调用，不能替代背压、取消、泄漏、阻塞运行时检测和代码评审。

### 3.2 新增依赖的用途与许可

| 依赖 | 本次用途 | 许可证 |
| --- | --- | --- |
| Spring Boot / WebFlux / Actuator / Security | 应用运行、探针和默认访问控制 | Apache-2.0 |
| Micrometer Prometheus | Prometheus 指标格式 | Apache-2.0 |
| JSpecify | 公共包默认非空注解 | Apache-2.0 |
| JUnit 5 | 参数化测试与测试运行 | EPL-2.0 |
| AssertJ | 测试断言 | Apache-2.0 |
| Reactor Test / Spring Security Test | 响应式测试基线与有效 CSRF 授权回归 | Apache-2.0 |
| ArchUnit | 模块与数据面依赖检查 | Apache-2.0 |
| JaCoCo | 覆盖率报告与门槛 | EPL-2.0 |
| CycloneDX Maven plugin | 生成依赖物料清单 | Apache-2.0 |

Spring 生态依赖版本由 Spring Boot 父 POM 管理，其他依赖与插件版本在根 POM 锁定。漏洞风险由 CI 内的 Trivy 根据公开数据库检查，SBOM 生成成功并不代表无漏洞。扫描任务尚未经远程运行验证时，不能声明依赖安全检查通过。

## 4. 验证记录

2026-12-24 在 Windows 11、Temurin 21.0.13 上完成本地验证。

| 验证项 | 结果 |
| --- | --- |
| `./mvnw.cmd -B -ntp clean verify` | 通过，根项目与七个子模块构建成功 |
| 错误码契约 | 20 项通过 |
| HTTP 冒烟 | 4 项通过 |
| 有效 CSRF、模拟登录用户与尾斜杠授权回归 | 3 项通过，总计 32 项测试通过 |
| 架构与声明依赖 | 5 项通过 |
| JaCoCo 行覆盖率 | common 27/27 行，bootstrap 21/21 行，启动 main 排除 |
| PARANOID 测试日志 | 最终通过轮次未出现 Netty 泄漏报告 |
| `python -I scripts/smoke.py` | 打包 JAR 启动、3 个健康探针、JVM 指标与访问拒绝验证通过，验证进程已停止 |
| Bash `./mvnw -v` | 通过，使用 Maven 3.9.16 与 JDK 21 |
| Compose 配置展开 | 提供测试占位密码时通过，缺少密码时按预期拒绝 |

首次远程验收中 Ubuntu 构建、HTTP 冒烟与 Compose 校验通过，Windows Wrapper、Gitleaks 容器目录所有权检查和依赖扫描失败。依赖扫描报告 18 项 HIGH/CRITICAL 漏洞，因此按 ADR-0011 将运行时升级至 Spring Boot 4.2.1，并使用平台原生 Wrapper、精确历史误报指纹和进程级 Git 目录信任修复 CI。修复后本地 `clean verify` 的 32 项测试与打包 JAR 冒烟通过，Gitleaks 对推送分支历史扫描通过，Trivy 0.69.3 使用官方漏洞数据库扫描更新后的 SBOM，HIGH/CRITICAL 为 0。远程提交 `ea3fa97` 的 [验收运行](https://github.com/Erfan817/Penstock/actions/runs/51507361121) 已全部通过，包含 Windows、Ubuntu、Gitleaks 与 Trivy。该记录对应 M0 的 32 项测试，后续 MVP 公共契约增量另有测试，不计入此历史基线。Trivy 对部分 SBOM 哈希算法提示不支持，扫描仍基于组件坐标完成，不等于证明不存在任何漏洞。Docker Desktop 已启动，M0 尚未新增数据库业务集成测试。

初次测试曾发现配置和测试断言错误，并出现未消费响应体的客户端缓冲区泄漏报告。修正后完整构建通过，最终日志未再出现该报告，尚未执行长期流式压力测试。

构建仍有 CycloneDX JSON Schema 关键字和测试工具 Mockito 动态代理的非阻断警告。它们不影响当前 JDK 21 构建，后续升级时需继续检查。

打包冒烟脚本需要 Python 3，只使用标准库，不是应用运行时依赖。它使用回环随机端口，不访问真实上游或公网，验证结束自动终止自行启动的进程。Windows 上的进程终止不证明 POSIX SIGTERM 排空行为，完整停机演练仍待实现业务链路后补充。

## 5. 进入 MVP 的后续工作

按现有路线图先完成 OpenAI 兼容入口的一条纵向链路，逐步加入真实契约与故障测试，再扩展第二协议。开工前需处理技术设计 §17 中必选协议、上游以及账务 RPO 的未决项。M0 验收时 ADR-0009 与 ADR-0010 均未批准。后续 MVP 的账务权威与恢复方案已按用户确认的完整性目标由 ADR-0012 替代 ADR-0009；独立组件验证不等于完整收费链路验收。ADR-0010 继续保持 Proposed。
