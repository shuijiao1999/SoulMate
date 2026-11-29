package com.love.soulmate.core

/**
 * 用户要求停止 / 或某个阶段触发了自动停止条件。
 *
 * ── 为什么住在 `core`，而不是 `engine.Orchestrator` 里（2026-11-29）──
 *   它原来是 `Orchestrator` 的**嵌套类**。麻烦不在于名字长，而在于**依赖方向**：
 *   抛出它的地方大多在 `ivy/`（`IvyBot` / `IvyThreadNavigator` / `IvyInboundRunner`），
 *   于是 `ivy` 包为了一个「只是个信号」的异常，必须 import 整个 `engine.Orchestrator`
 *   —— 而 `Orchestrator` 又 import 了 `ivy` 包，形成**包级循环依赖**。
 *   青藤要和 Soul 彻底剥离时，这条循环是第一个必须剪断的线：
 *   把信号下沉到 `core`（`ivy` / `engine` / `soul` / `xhs` 都依赖它）之后，
 *   `ivy/` 里就再没有任何 `engine.` 引用了。
 *
 * ── 语义一个字都没变 ──
 *   `RuntimeException` 的子类、`reason` 可空、message 固定 `"user requested stop"`。
 *   `Monitor` 仍然按**类名**认它（`contains("StopSignal")`），所以改名/搬家
 *   不会影响「监控里点停止」那条路径。
 *
 * @param reason null = **用户按了停止**；非 null = **自动停止**，值是触发停下的
 *   固定原因码（见 `IvyThreadNavigator.Reason.code`，不含任何原文）。
 */
class StopSignal(val reason: String? = null) : RuntimeException("user requested stop")
