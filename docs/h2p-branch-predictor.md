# H2P Branch Monitor & H2P-Perceptron Predictor 配置与实验指南

本文档说明 `wpc_h2ptable` 分支中新增的两套分支预测实验模块：

1. **验证版（`WithH2PMonitor`）**：在不改变任何分支预测行为的前提下，通过复用 `E36–E47`（Chipyard BOOM v3 为 `E50–E61`）性能计数器实时观测高误预测分支（Hard-to-Predict, H2P）的 **Top-8 / Top-16 / Top-32 误预测集中度**、**工作集换出抖动** 以及 **对 TAGE 分配压力/分配失败的占比**。
2. **H2P Table + 感知机接管 + TAGE 更新屏蔽（`WithH2PPredictor` 及多组控制变量预设 Mixin）**：在 Commit 端通过轻量化过滤表（HIT）识别 H2P 分支并晋升到前端 H2P Cache，屏蔽 Resident H2P PC 对 TAGE 的更新与分配，并用硬件友好的 **Hashed Chunked Perceptron**（支持 Global / Local [Commit-only vs SLHQ] / Path 三类历史源独立开关与组合，以及 v2 三项零额外 SRAM 轻量优化）在 F3 阶段接管预测。
3. **等存储 TAGE 扩容基线（`WithTAGELPlus8KB` / `WithTAGELPlus16KB`）**：将与 `h2p_all`（+7.5 KB）/ `h2p_all32`（+15 KB）相当的 SRAM 预算直接分配给 TAGE，用于公平对比。

默认基线配置（未叠加 `WithH2PMonitor` / `WithH2PPredictor`）与 `wpc_dev` 保持 **100% 行为一致**（包括 `E0–E63` 计数器定义与 120-bit BPD metadata 宽度）。

---

## 一、核心硬件微架构

### 1. 阶段一：H2P 动态跟踪覆盖监控器（`H2PConcentrationMonitor`）
- 位于 `BranchPredictor` 顶层，仅监听 commit 级 `io.update` 以及 `tage_alloc_attempt` / `tage_alloc_fail`，**对预测路径零干扰**。
- **统计口径说明（重要）**：
  - 内部维护三张**按物理 bank 分区**的 **Misra-Gries 衰减重击者表**：总容量 `8`（双 bank 下每 bank 4 项）、`16`（每 bank 8 项，与 `WithH2PAll` 容量 1:1 对齐）、`32`（每 bank 16 项，与 `WithH2PAll32` 容量 1:1 对齐）；单 bank 配置（如 `MediumBoom`）下则为 `8 / 16 / 32`。每累计 4096 次 commit 分支误预测执行一次全表计数右移衰减。
  - 该监控器度量的是**“容量为 K（按 bank 分区）的动态硬件 H2P 表在实际运行中的实时覆盖率、工作集换出抖动（`evict`）以及对应的 TAGE 分配压力占比”**，**并非全程序离线静态 PC 误预测直方图的 Top-K 集中度**（例如 32 个 PC 依次串行各误预测 1 万次时，动态 16 项表覆盖率接近 100%，而全程序静态 Top-16 为 50%）。若论文需同时给出全程序静态 Top-K 分布，应配合离线 PC 采样直方图相互印证。
- 精确输出 12 路事件到 `E36–E47`（详见第四节）。

### 2. 阶段二：H2P Table + Hashed Chunked Perceptron（`H2PBranchPredictorBank`）
- 作为 `ComposedBranchPredictorBank` 中挂在 `Loop/TAGE` 之后的最后一级 bank 组件自动启用（`enableH2PPredictor = true` 时生效）。
- **两级识别与竞争接管状态机**：
  - **Commit 侧 HIT 过滤表**：每 bank `16 sets × 2 ways`（32 项，2-way 组相联），记录高频误预测 PC；当 `misp_cnt >= 4` 时晋升到前端 H2P Cache。
  - **前端 H2P Cache**：默认全局 16 项（双 bank 下每 bank 8 项，`WithH2PAll32` 为全局 32 项 / 每 bank 16 项），寄存器全相联实现，F1 单周期 CAM 命中；若同一 bank 同包命中多个表项，F1 优先选择 `Resident` 表项（避免低编号 `Trial` 项饿死高编号 `Resident` 项）。
  - **Trial → Resident 竞争晋升与降级**：新晋升表项处于 `Trial` 状态，后台静默训练感知机但不接管预测；每当感知机预测正确而 TAGE 错时 `h2h_ctr += 2`，反之 `-= 2`。达到 `h2h_ctr >= +4` 晋升为 `Resident`（F3 接管预测并屏蔽 TAGE 更新/分配）；若之后模式失效跌至 `h2h_ctr <= -4` 自动降级回 `Trial` 交还 TAGE。
  - **周期衰减与热项保护**：每 2048 个含分支 commit 包对 `misp_cnt` / `misp_score` 右移衰减；`misp_score` 加分采用严格饱和算术（`>= 251` 饱和到 `255`，无回绕）；Resident 项在救回 TAGE 误预测时提升 `misp_score` 并维持活跃下限。
- **Hashed Chunked Perceptron 与时序流水**：
  - 每启用一类历史源分配 **4 张权重表**，每张表为 `(entriesPerBank × 32 rows) × 10 bit`（`4-bit generation tag + 6-bit signed weight`）的 `SyncReadMem`。`gen = 0` 严格保留给已清零/无效行，活跃表项使用 `gen = 1..15`；正常替换仅递增 `gen` 实现 $O(1)$ 懒清零，当某槽位 `gen` 到达 `15` 再次被替换时，自动触发非阻塞 32 周期后台清零（写回 `gen = 0, w = 0`，仅占用非训练周期），杜绝世代回绕导致旧 PC 权重复活。
  - **F1**：H2P Cache CAM 查表 + 拼装局部历史（含 SLHQ 队列及本拍入队 0 周期旁路）+ 发起严格 `h2pIdxSz + 5` 位宽的权重 SRAM 读。
  - **F2**：接收权重 SRAM 输出 + 浅层有符号加法树求和（最多 12 表 + bias）+ 寄存器锁存 `s3_pred` 与 `s3_train`。
  - **F3**：仅做 **1 级 2:1 Mux**（当 `s3_resident` 为真时覆写 `resp_in.f3(slot).taken`），不增加 F3 关键路径延迟。
  - **Commit 更新（`s0_update → s1_update`）**：两拍 RMW 权重更新 + 同位宽 1 项写旁路寄存器；仅在误预测或置信度低于训练阈值 `|sum| < theta` 时更新权重。每个权重表 `SyncReadMem` 的重置扫描、训练写回与世代后台清零已合并为**单写口 `1W2R`（`write,read,read`）**，消除 `3W2R` 多写口带来的 FPGA 寄存器膨胀，便于 Vivado 干净推断 LUTRAM / BRAM。
- **三类历史源与 SLHQ 推测局部历史机制（含精确性边界说明）**：
  - **Global History (`G`)**：4 张折叠全局历史表，历史长度 `[4, 12, 28, 64]`（复用 BOOM 现有 `f1_ghist`）。
  - **Path History (`P`)**：在 `GlobalHistory` 中可选携带 `32-bit PHR`（每次 taken CFI 左移 2 bit 并异或 CFI PC 签名），随 FTQ 自动保存和精确回滚；4 张折叠路径表，历史长度 `[6, 12, 20, 32]`。
  - **Local History (`L`)**：仅针对前端 H2P Cache 内的 8/16 个热项维护 `16-bit` 局部历史（4 张表，长度 `[4, 8, 12, 16]`），提供两种严格对照模式：
    - `localSpeculative = false`（**Commit-only LHT**）：仅在 commit 时移位，无推测修复。
    - `localSpeculative = true`（**SLHQ 推测局部历史队列**）：默认每 bank **16 项** FIFO（可通过 `slhqEntries` 配置），每项携带 `(ftq_idx, h2p_idx, gen, slot, taken)`；F1 查表时按 `h2p_idx + gen` 双重匹配扫描 SLHQ 并将**本拍正在入队 FTQ 的项**一并 0 周期旁路到 `commitLhist`；Commit（`s0_update`）原子出队并移位 `commitLhist`；重导向时按 `ftqDist(bpd_ptr_d1, ftq_idx)` 1 周期精确回滚；表项替换同时保护 SLHQ 队列、本拍入队及 F2/F3 在途引用，且入队时校验 `cache(h2p_idx).gen === info.gen`，彻底防止跨 PC 局部历史污染。
    - **SLHQ 精确性边界**：SLHQ 追踪的是**“已入队 FTQ（含本拍入队）且未发生队满丢弃的在途 H2P 实例”**；对于尚处于前端 F1→F4 流水线（1~3 拍内背靠背取指、尚未入队 FTQ）的实例不做前端前递，且若单 bank 在途 H2P 超过 `slhqEntries`（默认 16 项）时停止入队而不阻塞取指。因此 `WithH2PLocalSpec` vs `WithH2PLocalCommit` 衡量的是 **FTQ 级推测局部历史** 相对 **Commit 级滞后局部历史** 的收益。
- **TAGE 更新屏蔽（`h2pSuppressTage`）**：
  - 启用感知机（`!h2pSuppressOnly`）时，仅对**该动态取指包中实际由感知机以 Resident 身份接管预测的那一个槽位**（`s1_u_meta.hit && s1_u_meta.resident`）屏蔽 `TageBranchPredictorBank` 的 provider 更新、mispredict 分配及 `u` 清零，并同步门控 `tage_alloc_attempt`——若同 bank 存在第二个 Resident 分支未被 F1 选中接管，则该分支继续由 TAGE 预测并正常更新 TAGE，保证“接管、训练、屏蔽”范围严格一致。
  - 在 `WithH2PSuppressOnly` 消融模式下，表项进入 H2P Cache 即置 `resident = true`（不实例化感知机 SRAM），屏蔽本 bank 所有 Resident 表项对 TAGE 的写操作。

### 3. v2 轻量级改进机制（基于 `All 16` / `All 32`，三项独立不组合，+0 KB SRAM）
针对 v1 实测暴露的误晋升、低置信度硬覆写及多历史源噪声耦合问题，v2 引入三项极轻量改进，各自独立封装为 16/32 项预设 Mixin（均**不新增任何 SRAM**，且 `bpdMaxMetaLength = 160` 保持不变）：
1. **更高晋升门槛（`HighThresh`：`hitPromoteThresh = 8, resPromoteThresh = 12`）**：
   - HIT→Cache 误预测门槛从 `4` 提高到 `8`，Trial→Resident 净胜门槛从 `h2h_ctr >= 4`（净胜 2 次）提高到 `h2h_ctr >= 12`（净胜 6 次），大幅减少偶发噪声分支误晋升及 Resident 抖动。
   - 硬件开销：**0 SRAM、0 FF、~0 LUT**（仅替换常量比较器）。
2. **Resident 置信度门控（`ConfGate`：`confGate = true, confThresh = 8`）**：
   - F2 复用已有绝对值 `s2_abs = |s2_sum|`，仅当 `s2_resident && (|s2_sum| >= 8)` 时才在 F3 覆写 TAGE 并在 Commit 屏蔽 TAGE 更新/分配；低置信度实例自动回退到 TAGE 预测并允许 TAGE 正常训练，同时感知机继续后台学习，且不对未接管的低置信度猜测惩罚 `h2h_ctr` 或锁死 `misp_score`。
   - 硬件开销：**0 SRAM、0 FF、每 bank ~10 LUT**。
3. **按分支自适应历史源选择（`AdaptiveSel`：`adaptiveSel = true, adaptiveThresh = 4`）**：
   - 复用 F2 已读出的 12 张权重表，拆分为 `sumG / sumL / sumP` 三个部分和，并行评估 4 个候选历史子集 `{0: All(G+L+P), 1: G+L, 2: G+P, 3: L}`（对应自适应训练阈值 `theta = 30 / 22 / 22 / 14`）；每个 H2P Cache 项仅增加 3 个 6-bit 有符号相对胜负计数器（`sel_gl / sel_gp / sel_l`，相对 `All` 按 ±1 更新，每 2048 个分支包算术右移衰减且 `-1→0`）和 2-bit `sel_mode`。当某子集净胜 `All` 达 `>= 4` 时自动切换至该子集；训练写使能按表门控（活跃历史源按 `s1_u_do_train` 正常训练，非活跃历史源仅在 `All` 自身误预测时轻度更新以保留阶段切换恢复能力）。
   - 硬件开销：**0 SRAM、每表项 20 FF**（16 项共 320 FF，32 项共 640 FF），`H2PMeta` 仅增加 6 bit（总计 150 bit `<= 160` bit，FTQ SRAM 零增长）。

### 4. 相对完整 Bullseye 论文的其余已知简化
在分析实验数据时，应按当前实际硬件行为解释结果：
- **v1 默认基线**（`WithH2PAll` 等）保持 `HIT >= 4`、`h2h_ctr >= 4`、无置信度门控与全历史源累加，用于和 v2 三项单项改进形成严格控制变量对照。
- **HIT 识别条件**：按绝对误预测次数阈值（`misp_cnt >= hitPromoteThresh` + 周期衰减）触发晋升，未统计每个 PC 的执行次数与误预测率分母。
- **PHR 构造与范围**：当前 PHR 仅混合 taken CFI 的 PC 签名（不含 target 地址），且仅馈入 H2P 感知机，未修改 TAGE 索引。
- **SLHQ 与 metadata**：SLHQ 为每 bank 16 项，启用 H2P 预测器时 `bpdMaxMetaLength` 自动提升至 `>= 160`（用于随 FTQ 携带 `H2PMeta` 含可选 16-bit 局部历史及 6-bit 自适应元数据）。

---

## 二、全部配置清单与控制变量对照表

所有预设 Mixin 均定义在 [`boom_scala/common/config-mixins.scala`](file:///root/project/boom_stop/boom_scala/common/config-mixins.scala) 中（包名为 `boom.common`，Chipyard v3 中为 `boom.v3.common`）。

| 编号 | Scala Mixin 类名 | 推荐 Vivado 比特流名 | 功能角色 | G | L | SLHQ | P | TAGE 屏蔽 | 表项数 | LargeBoom BPD SRAM |
| :---: | --- | --- | --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| 0 | *(Baseline，无 Mixin)* | `base_tagel` | 原始 TAGE-L 基线（`wpc_dev`） | - | - | - | - | - | - | 28 KB |
| 1 | `WithH2PMonitor` | `h2p_mon` | **阶段一：H2P 集中度验证版**（零预测改动） | - | - | - | - | - | Top 8/16/32 | 28 KB (+0 KB) |
| 2 | `WithH2PSuppressOnly` | `h2p_sup_only` | **消融 A**：仅屏蔽 H2P 写 TAGE，不启用感知机 | ✗ | ✗ | ✗ | ✗ | ✓ | 16 | 28 KB (+0 KB) |
| 3 | `WithH2PGlobal` | `h2p_g` | **单历史源**：仅 Global History 感知机 | ✓ | ✗ | ✗ | ✗ | ✓ | 16 | 30 KB (+2.5 KB) |
| 4 | `WithH2PPath` | `h2p_p` | **单历史源**：仅 Path History (PHR) 感知机 | ✗ | ✗ | ✗ | ✓ | ✓ | 16 | 30 KB (+2.5 KB) |
| 5 | `WithH2PLocalCommit` | `h2p_l_com` | **单历史源（对照）**：Local 仅 Commit LHT（无 SLHQ） | ✗ | ✓ | ✗ | ✗ | ✓ | 16 | 30 KB (+2.5 KB) |
| 6 | `WithH2PLocalSpec` | `h2p_l_slhq` | **单历史源（方案）**：Local + SLHQ 推测修复 | ✗ | ✓ | ✓ | ✗ | ✓ | 16 | 30 KB (+2.5 KB) |
| 7 | `WithH2PGlobalPath` | `h2p_gp` | **双历史源**：Global + Path | ✓ | ✗ | ✗ | ✓ | ✓ | 16 | 33 KB (+5.0 KB) |
| 8 | `WithH2PGlobalLocal` | `h2p_gl` | **双历史源**：Global + Local(SLHQ) | ✓ | ✓ | ✓ | ✗ | ✓ | 16 | 33 KB (+5.0 KB) |
| 9 | `WithH2PGlobalLocalCommit` | `h2p_gl_com` | **SLHQ 消融（GL）**：Global + Local(Commit-only) | ✓ | ✓ | ✗ | ✗ | ✓ | 16 | 33 KB (+5.0 KB) |
| 10 | `WithH2PAll` | `h2p_all` | **完整版（16 项）**：Global + Local(SLHQ) + Path + 屏蔽 | ✓ | ✓ | ✓ | ✓ | ✓ | 16 | 35 KB (+7.5 KB) |
| 11 | `WithH2PAllCommit` | `h2p_all_com` | **SLHQ 消融（All16）**：All(16) 改 Commit-only LHT | ✓ | ✓ | ✗ | ✓ | ✓ | 16 | 35 KB (+7.5 KB) |
| 12 | `WithH2PAllNoSuppress` | `h2p_all_nosup` | **屏蔽消融**：完整版关闭 TAGE 屏蔽（SLHQ） | ✓ | ✓ | ✓ | ✓ | ✗ | 16 | 35 KB (+7.5 KB) |
| 13 | `WithH2PAllNoSuppressCommit` | `h2p_all_nosup_com` | **SLHQ 消融（NoSup）**：NoSup 改 Commit-only LHT | ✓ | ✓ | ✗ | ✓ | ✗ | 16 | 35 KB (+7.5 KB) |
| 14 | `WithH2PAll32` | `h2p_all32` | **容量消融（32 项）**：完整版 32 项（SLHQ） | ✓ | ✓ | ✓ | ✓ | ✓ | 32 | 43 KB (+15.0 KB) |
| 15 | `WithH2PAll32Commit` | `h2p_all32_com` | **SLHQ 消融（All32）**：All(32) 改 Commit-only LHT | ✓ | ✓ | ✗ | ✓ | ✓ | 32 | 43 KB (+15.0 KB) |
| 16 | `WithTAGELPlus8KB` | `tage_plus8k` | **等存储 TAGE 对照（~+7.5 KB）**：扩容 T1/T3/T4/T5 | - | - | - | - | - | - | 35 KB (+7.6 KB, 含 u 位 +8.9 KB) |
| 17 | `WithTAGELPlus16KB` | `tage_plus16k` | **等存储 TAGE 对照（~+15 KB）**：全表 2× 且 T5 4× | - | - | - | - | - | - | 43 KB (+15.25 KB, 含 u 位 +17.75 KB) |
| 18 | `WithH2PAllHighThresh` | `h2p_all_hi` | **v2-1 更高晋升门槛（16 项）**：`HIT>=8, Res>=12` | ✓ | ✓ | ✓ | ✓ | ✓ | 16 | 35 KB (+0 KB vs `all`) |
| 19 | `WithH2PAll32HighThresh` | `h2p_all32_hi` | **v2-1 更高晋升门槛（32 项）**：`HIT>=8, Res>=12` | ✓ | ✓ | ✓ | ✓ | ✓ | 32 | 43 KB (+0 KB vs `all32`) |
| 20 | `WithH2PAllConfGate` | `h2p_all_conf` | **v2-2 Resident 置信度门控（16 项）**：`\|sum\|>=8` 才覆写与屏蔽 | ✓ | ✓ | ✓ | ✓ | ✓ | 16 | 35 KB (+0 KB vs `all`) |
| 21 | `WithH2PAll32ConfGate` | `h2p_all32_conf` | **v2-2 Resident 置信度门控（32 项）**：`\|sum\|>=8` 才覆写与屏蔽 | ✓ | ✓ | ✓ | ✓ | ✓ | 32 | 43 KB (+0 KB vs `all32`) |
| 22 | `WithH2PAllAdaptive` | `h2p_all_adap` | **v2-3 自适应历史源选择（16 项）**：`{All,G+L,G+P,L}` 竞争选择 | ✓ | ✓ | ✓ | ✓ | ✓ | 16 | 35 KB (+0 KB vs `all`, +320 FF) |
| 23 | `WithH2PAll32Adaptive` | `h2p_all32_adap` | **v2-3 自适应历史源选择（32 项）**：`{All,G+L,G+P,L}` 竞争选择 | ✓ | ✓ | ✓ | ✓ | ✓ | 32 | 43 KB (+0 KB vs `all32`, +640 FF) |

> **等存储 TAGE 扩容表配置明细**（保持 6 张表、`bpdMaxMetaLength = 120` 与基线 `E0–E63` 计数器定义完全不变）：
> - 基线 `WithTAGELBPD`：`Seq((128,2,7), (128,4,7), (256,8,8), (256,16,8), (128,32,9), (128,64,9))`（TAGE 12.0 KB / 含 u 位 14.0 KB，总 BPD 28 KB）
> - `WithTAGELPlus8KB`：`Seq((128,2,7), (256,4,7), (256,8,8), (512,16,8), (256,32,9), (256,64,9))`（TAGE +7.6 KB / 含 u 位 +8.9 KB，总 BPD 35 KB，等存储对照 `h2p_all`）
> - `WithTAGELPlus16KB`：`Seq((256,2,7), (256,4,7), (512,8,8), (512,16,8), (256,32,9), (512,64,9))`（TAGE +15.25 KB / 含 u 位 +17.75 KB，总 BPD 43 KB，等存储对照 `h2p_all32`）

### 推荐的控制变量实验对比组
1. **论证动机（阶段一）**：跑 `h2p_mon` 对比 `base_tagel` → 确认 IPC 与 MPKI 完全一致，并提取全套 SPEC benchmark 的 `h2p_top{8,16,32}_misp_share`、`h2p_top{16,32}_tage_alloc_att_share`、`h2p_top{16,32}_evict`。
2. **单历史源贡献拆解**：`base_tagel` vs `h2p_sup_only` vs `h2p_g` vs `h2p_p` vs `h2p_l_slhq`。
3. **SLHQ 全背景控制变量消融（5 对）**：`h2p_l_com` vs `h2p_l_slhq`、`h2p_gl_com` vs `h2p_gl`、`h2p_all_com` vs `h2p_all`、`h2p_all_nosup_com` vs `h2p_all_nosup`、`h2p_all32_com` vs `h2p_all32`（系统评估 SLHQ 在多历史源背景下的真实净收益与复杂度权衡）。
4. **等存储公平对比（核心论文基准）**：`tage_plus8k` vs `h2p_all`（总 BPD 同为 35 KB）、`tage_plus16k` vs `h2p_all32`（总 BPD 同为 43 KB），检验相同存储预算下“直接扩 TAGE”与“H2P-Perceptron”的性能差异。
5. **历史源融合增益**：`h2p_g` → `h2p_gp` / `h2p_gl` → `h2p_all`。
6. **TAGE 屏蔽机制消融**：`h2p_all_nosup` vs `h2p_all`（以及 `base_tagel` vs `h2p_sup_only`），同时观察 `tage_alloc_attempt`、`tage_alloc_fail` 和整体 BR MPKI 变化。
7. **H2P Cache 容量敏感度**：`h2p_all`（16 项）vs `h2p_all32`（32 项），结合 `h2p_mon` 测得的 Top-16 vs Top-32 集中度曲线互证。
8. **v2 三项单项轻量优化消融（各自控制变量）**：
   - 16 项组：`h2p_all` vs `h2p_all_hi` / `h2p_all_conf` / `h2p_all_adap`（同步对照等存储 `tage_plus8k`）
   - 32 项组：`h2p_all32` vs `h2p_all32_hi` / `h2p_all32_conf` / `h2p_all32_adap`（同步对照等存储 `tage_plus16k`）
   - 后续可根据这 6 组 FPGA 实测结果筛选正收益项再做组合。

---

## 三、如何组合配置生成比特流 / 仿真器

> **关键顺序要求**：在 Chisel/Rocket-Chip 的 `Config` 链中，`WithH2P*` **必须放在 `WithNLargeBooms` / `WithTAGELBPD` 的左侧（前面）**，这样 `up(TilesLocated(InSubsystem), site)` 才能读到并改写已创建的 `BoomCoreParams`（包括自动将 `bpdMaxMetaLength` 从 120 扩展至 `>= 160`）。

### 1. 在 `boom_stop` / Vivado FPGA 顶层 Config 中使用
```scala
import boom.common._

// 示例 1：阶段一验证版（H2P 集中度监控）
class LargeBoomH2PMonitorConfig extends Config(
  new WithH2PMonitor ++
  new LargeBoomConfig
)

// 示例 2：SLHQ 局部历史版本
class LargeBoomH2PLocalSpecConfig extends Config(
  new WithH2PLocalSpec ++
  new LargeBoomConfig
)

// 示例 3：完整三历史源版（16 项）
class LargeBoomH2PAllConfig extends Config(
  new WithH2PAll ++
  new LargeBoomConfig
)

// 示例 4：自定义参数组合（如 32 项仅 Local+SLHQ、32-bit 局部历史等）
class CustomH2PConfig extends Config(
  new WithH2PPredictor(
    entries          = 32,
    useGlobal        = false,
    useLocal         = true,
    localSpeculative = true,
    usePath          = false,
    localLength      = 16,
    slhqEntries      = 16,
    suppressTage     = true
  ) ++
  new LargeBoomConfig
)
```

### 2. 在 Chipyard v3 Verilator 中直接使用（下划线组合）
```bash
make -C /root/project/chipyard-boom/chipyard-1.13.0/sims/verilator \
  CONFIG=boom.v3.common.WithH2PAll_LargeBoomV3Config
```
*(合法性约束：不可同时启用 `enableH2PMonitor` 与 `enableH2PPredictor`；启用 `WithH2PPredictor` 且非 `suppressOnly` 时，至少需要启用 G/L/P 中的一项；`entries`、`slhqEntries` 须为 2 的幂。违反将在 Chisel elaboration 阶段触发 `require` 报错。)*

---

## 四、性能计数器 `E36–E47` 定义与日志解析

`E0–E35` 与 `E48–E63` 保持与 `wpc_dev` 完全不变；启用 `WithH2PMonitor` 或 `WithH2PPredictor` 时，复用 `E36–E47`（Chipyard BOOM v3 为 `E50–E61`）：

### 1. `WithH2PMonitor` 模式（[`eventlist.h2p_monitor`](file:///root/project/boom_stop/log_process/read_counter/eventlist.h2p_monitor)）

| `boom_stop` ID | BOOM v3 ID | 事件名 | 含义 |
| :---: | :---: | --- | --- |
| E36 | E50 | `h2p_top8_misp` | Top-8 表命中的 commit 条件分支误预测次数 |
| E37 | E51 | `h2p_top16_misp` | Top-16 表命中的 commit 条件分支误预测次数 |
| E38 | E52 | `h2p_top32_misp` | Top-32 表命中的 commit 条件分支误预测次数 |
| E39 | E53 | `h2p_top8_br` | Top-8 表命中的 commit 条件分支总执行次数 |
| E40 | E54 | `h2p_top16_br` | Top-16 表命中的 commit 条件分支总执行次数 |
| E41 | E55 | `h2p_top32_br` | Top-32 表命中的 commit 条件分支总执行次数 |
| E42 | E56 | `h2p_top16_evict` | Top-16 表换出次数（衡量 16 项工作集抖动） |
| E43 | E57 | `h2p_top32_evict` | Top-32 表换出次数（衡量 32 项工作集抖动） |
| E44 | E58 | `h2p_top16_tage_alloc_att` | Top-16 分支引发的 TAGE 分配尝试次数 |
| E45 | E59 | `h2p_top16_tage_alloc_fail` | Top-16 分支引发的 TAGE 分配失败次数 |
| E46 | E60 | `h2p_top32_tage_alloc_att` | Top-32 分支引发的 TAGE 分配尝试次数 |
| E47 | E61 | `h2p_top32_tage_alloc_fail` | Top-32 分支引发的 TAGE 分配失败次数 |

### 2. `WithH2PPredictor` 模式（[`eventlist.h2p_predictor`](file:///root/project/boom_stop/log_process/read_counter/eventlist.h2p_predictor)）

| `boom_stop` ID | BOOM v3 ID | 事件名 | 含义 |
| :---: | :---: | --- | --- |
| E36 | E50 | `h2p_hit_br` | Commit 时命中 H2P Cache（含 Trial 与 Resident）的条件分支数 |
| E37 | E51 | `h2p_resident_br` | Commit 时处于 Resident 接管状态的条件分支数 |
| E38 | E52 | `h2p_misp_resident` | Resident 接管状态下仍发生误预测的条件分支数 |
| E39 | E53 | `h2p_perc_win` | 感知机预测正确且 TAGE/Base 预测错误的次数（救回误预测） |
| E40 | E54 | `h2p_tage_win` | TAGE/Base 预测正确且感知机预测错误的次数 |
| E41 | E55 | `h2p_suppress_br` | 被屏蔽写 TAGE 的 commit 条件分支总数 |
| E42 | E56 | `h2p_suppress_alloc` | 被屏蔽的 TAGE 误预测分配次数（恒有 `tage_alloc_attempt + h2p_suppress_alloc == 总条件分支误预测`） |
| E43 | E57 | `h2p_promote_hit` | HIT 表向前端 H2P Cache 晋升的次数 |
| E44 | E58 | `h2p_promote_res` | Trial → Resident 晋升次数 |
| E45 | E59 | `h2p_demote_res` | Resident → Trial 降级次数 |
| E46 | E60 | `h2p_slhq_hit` | F1 阶段命中 SLHQ 推测局部历史旁路的次数 |
| E47 | E61 | `h2p_slhq_squash` | 分支重导向/冲刷触发 SLHQ 精确回滚的次数 |

### 3. 日志解析命令
[`log_process/read_counter/readlog.py`](file:///root/project/boom_stop/log_process/read_counter/readlog.py) 已内置对应的比率派生指标（如 `h2p_top{8,16,32}_misp_share`、`h2p_resident_br_share`、`h2p_resident_misp_rate` 等），运行 FPGA 采样日志后可直接解码：
```bash
cd /root/project/boom_stop/log_process/read_counter

# 阶段一验证版日志解码
./readlog.py /path/to/h2p_mon.log eventlist.h2p_monitor

# 阶段二 H2P 预测器日志解码
./readlog.py /path/to/h2p_all.log eventlist.h2p_predictor
```

---

## 五、Verilator 验证记录

- **Scala 编译与 RTL 综合（`make verilog`）**：全部配置（Baseline、`WithH2PMonitor`、全部 v1/Part A/v2 `WithH2P*` 与 `WithTAGELPlus8KB/16KB` on `LargeBoomV3Config`，以及单 bank `WithH2PAll_MediumBoomV3Config` / `WithH2PAllAdaptive_MediumBoomV3Config`）均零错误生成 Verilog；已核验所有 v2 配置的 BPD 总容量严格保持 `35 KB`（16 项）/ `43 KB`（32 项）零额外 SRAM，且权重表已优化为单写口 **`1W2R`（`write,read,read`）**。
- **模块级 Verilator 单元测试（`H2PUnitTest` + `H2PRegressionTest` + `H2PV2Test`）**：逐拍验证通过：
  - `H2PConcentrationMonitor` 按 bank 分区跟踪、换出计数与 TAGE 分配压力联动；
  - Global 权重表在 H2P Cache 槽位 `0` 与 `4` 间的完全隔离及写旁路命中；
  - 同 bank 双 Resident 分支仅屏蔽实际接管槽位、未接管 Resident 分支继续正常更新 TAGE；
  - SLHQ 同拍入队 0 周期旁路、替换保护、更老包重导向精确回滚以及迟到旧世代 `gen` 入队拒绝；
  - `misp_score` 252→255 严格饱和无回绕、4-bit `gen` 满 15 触发非阻塞 32 拍后台清零；
  - **v2 专项验证（`H2PV2Test`，33 条断言全部通过）**：`decaySInt6` 负数算术右移与 `-1→0` 精确性；`HighThresh`（第 7 次误预测不晋升 HIT、第 8 次晋升，`h2h_ctr=10` 不晋升 Resident、`12` 晋升）；`ConfGate`（低置信度 `|sum|<8` 不覆写 F3、不屏蔽 TAGE、不误降级且持续训练，待 `|sum|>=8` 后正常覆写并屏蔽）；`AdaptiveSel`（在 G+P 权重被噪声污染 `+32` 时自动从 `All(0)` 切至 `L(3)` 并在 0/1 交替分支上恢复高准确度接管）。
- **全核 Verilator 端到端实测**（通过 `rv64ui-p-beq/jal/jalr`、`rv64uc-p-rvc` 及含 3 路随机噪声分支 + 1 路 11 步局部周期 H2P 分支的 `h2p_bench.riscv`，所有配置退休指令数 `16566` 与校验和 `6596462484250847284` 100% 一致）：

| 配置 | `h2p_bench` Cycles | IPC | `b2_misp` | `tage_alloc_att` | 关键 `E50–E61` 观测 |
| --- | ---: | ---: | ---: | ---: | --- |
| `LargeBoomV3Config` (Baseline) | 15,555 | 1.065 | 746 | 746 | `tage_alloc_t0..t5` 之和 = 746 |
| `WithH2PMonitor_LargeBoomV3Config` (banked) | **15,555** | **1.065** | **746** | **746** | 与 Baseline 逐周期一致；`top8/16/32_misp = 683 / 735 / 735`，`top16_att = 735` |
| `WithTAGELPlus8KB_LargeBoomV3Config` | 15,218 | 1.089 (+2.2%) | 713 (-33) | 713 | 35 KB 等存储 TAGE 基线；保持原 `E0–E63` 计数器定义 |
| `WithH2PLocalCommit_LargeBoomV3Config` | 14,682 | 1.128 (+5.9%) | 669 (-77) | 291 | `suppress_alloc=378`（`291+378=669`），`slhq_hit=0` |
| `WithH2PAllCommit_LargeBoomV3Config` | 13,872 | 1.194 (+12.1%) | 588 (-158) | 180 | `suppress_alloc=408`（`180+408=588`），`slhq_hit=0` |
| `WithH2PLocalSpec_LargeBoomV3Config` | 13,288 | 1.247 (+17.1%) | 519 (-227) | 287 | `suppress_alloc=232`（`287+232=519`），`slhq_hit=3979`，`slhq_squash=925` |
| `WithH2PAll_LargeBoomV3Config` (v1) | 13,261 | 1.249 (+17.3%) | 517 (-229) | 335 | `suppress_alloc=182`（`335+182=517`），`prom_res=7, dem=2`，`slhq_hit=4031` |
| `WithH2PAllHighThresh_LargeBoomV3Config` (v2) | 13,316 | 1.244 (+16.8%) | 520 (-226) | 512 | `suppress_alloc=8`（`512+8=520`），`prom_res=2, dem=0`，Resident 误预测率 `10.6%→0.96%` |
| `WithH2PAllAdaptive_LargeBoomV3Config` (v2) | 13,116 | 1.263 (+18.6%) | 502 (-244) | 296 | `suppress_alloc=206`（`296+206=502`），较 v1 再降 15 次误预测 |
| `WithH2PAllConfGate_LargeBoomV3Config` (v2) | **12,955** | **1.279 (+20.1%)** | **487 (-259)** | 314 | `suppress_alloc=173`（`314+173=487`），`dem=1`，较 v1 再降 30 次误预测 |
