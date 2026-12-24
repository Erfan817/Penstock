# ADR-0011：受支持运行时与跨平台构建校验

- 状态：Accepted
- 日期：2026-12-24
- 关联需求：M0、NFR-1、NFR-8

## 背景

M0 首次远程验收在依赖清单中报告 18 项 HIGH/CRITICAL 漏洞。Spring Boot 3.5.16 与 Spring Framework 6.2.19 在相关公告中没有该分支的修复版本。公告 GHSA-qrf8-rpgm-gx6r 与 GHSA-j9f9-w8pj-32f8 分别列出了较新主版本的修复范围。Maven Central 提供 Spring Boot 4.2.1 稳定发行版。

Windows runner 使用 Bash Wrapper 时，在缺少 unzip 的环境中改下载 tar.gz，随后无法通过配置中的 ZIP SHA-256 校验。Gitleaks 容器还因仓库文件所有者不同而拒绝执行 git。

## 决策

1. 保留 Java 21 与模块边界，将 Spring Boot 基线升级为 4.2.1，采用其 BOM 管理兼容的 Spring、Jackson、Reactor 与 Netty 版本。同步迁移安全自动配置和测试 starter，不单独混用 Spring Framework 主版本。
2. Windows CI 使用原生 mvnw.cmd，Linux CI 使用 Bash mvnw。继续锁定 Maven 3.9.16 的 ZIP 与 SHA-256，禁止取消发行包校验。
3. 仅在密钥扫描步骤中通过 GIT_CONFIG_COUNT 为容器仓库路径设置 safe.directory，不修改用户全局 Git 配置。
4. 保持 HIGH/CRITICAL 漏洞阻断和完整历史密钥扫描。原始文档中的公开 keyPrefix 示例通过精确的提交、文件、规则和行号指纹处理误报，当前示例使用显式占位符。禁止按目录、历史区间或漏洞严重度扩大忽略范围。
5. 基线升级必须通过完整测试、打包 JAR HTTP 冒烟、Gitleaks、Trivy 和 Linux/Windows 远程构建。升级本身不等于这些检查通过，实际状态见 docs/09-development-baseline.md。

## 后果

运行时与测试依赖发生主版本迁移，目前尚无业务代码，迁移范围局限于基础装配和测试。新增功能应使用 Spring Boot 4 的模块与 Jackson 3 API。安全漏洞数据库会持续变化，每次交付仍需运行扫描。

## 备选方案

- 保留旧版本并忽略漏洞，无法满足当前质量门禁。
- 只覆盖 Spring Framework、Netty 和 Jackson 版本，会引入跨主版本组合，也不能修复旧 Spring Boot 本身的公告问题。
- 移除 Wrapper 校验或关闭历史密钥扫描，会降低现有保护，不采用。
