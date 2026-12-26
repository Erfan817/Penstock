# ADR-0002：数据面全响应式，控制面阻塞 JDBC 且线程隔离

- 状态：Accepted
- 日期：2026-12-22
- 关联需求：NFR-1、NFR-2、FR-6.1

## 背景

数据面需要支撑 10,000+ 并发 SSE 长连接，额外 TTFT 损耗 P99 < 10ms，不能使用阻塞 IO。控制面（管理 API、统计查询）以 CRUD 与聚合查询为主，使用 jOOQ/MyBatis 等阻塞 JDBC 的开发效率更高。

## 决策

- 数据面基于 Spring WebFlux + Reactor Netty EventLoop，所有 Redis/上游/账单写入均为响应式；CPU 密集操作（JTokkit）通过有界调度器切换。
- 控制面允许使用阻塞 JDBC，但必须通过 `penstock-control-db` 虚拟线程执行器（有界并发）执行，并通过 `subscribeOn` 与 EventLoop 隔离。
- 禁止在数据面路径调用 `.block()`、`Thread.sleep`、同步 JDBC 或同步文件 IO，由 ArchUnit 测试约束。

## 后果

**正面**

- 数据面延迟低、连接密度高。
- 控制面开发简单，无需为所有查询编写响应式 SQL。

**负面**

- 同一进程存在两种编程模型，需要开发者明确区分并遵守规范。
- 控制面数据库慢查询会占用其专用线程池，需独立监控与限流。

## 备选方案

- **全链路 R2DBC**：控制面复杂查询与分页支持较弱，团队成本高。
- **控制面独立服务（Spring MVC）**：增加部署与调用复杂度，首期不必要。
- **全链路虚拟线程**：与 Reactor Netty 流式背压模型结合不成熟，风险较高。
