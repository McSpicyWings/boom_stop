# H2P Branch Monitor & H2P-Perceptron Predictor 配置与实验指南

本文档说明 `wpc_h2ptable` 分支中新增的两套分支预测实验模块：

1. **验证版（`WithH2PMonitor`）**：在不改变任何分支预测行为的前提下，通过复用 `E36–E47`（Chipyard BOOM v3 为 `E50–E61`）性能计数器实时观测高误预测分支（Hard-to-Predict, H2P）的 **Top-8 / Top-16 / Top-32 误预测集中度**、**工作集换出抖动** 以及 **对 TAGE 分配压力/分配失败的占比**。
2. **H2P Table + 感知机接管 + TAGE 更新屏蔽（`WithH2PPredictor` 及 10 组控制变量预设 Mixin）**：在 Commit 端通过轻量化过滤表（HIT）识别 H2P 分支并晋升到前端 H2P Cache，屏蔽 Resident H2P PC 对 TAGE 的更新与分配，并用硬件友好的 **Hashed Chunked Perceptron**（支持 Global / Local [Commit-only vs SLHQ] / Path 三类历史源独立开关与组合）在 F3 阶段接管预测。

默认基线配置（未叠加 `WithH2PMonitor` / `WithH2PPredictor`）与 `wpc_dev` 保持 **100% 行为一致**（包括 `E0–E63` 计数器定义与 120-bit BPD metadata 宽度）。

---

## 一、核心硬件微架构

### 1. 阶段一：H2P 集中度监控器（`H2PConcentrationMonitor`）
- 位于 `BranchPredictor` 顶层（跨 bank 全局统计），仅监听 commit 级 `io.update` 以及 `tage_alloc_attempt` / `tage_alloc_fail`，**对预测路径零干扰**。
- 内部维护三张独立的 **Misra-Gries 衰减重击者表**：`Top-8`、`Top-16`、`Top-32`（每项记录 `(bankPc, slot, cnt)`；每累计 4096 次 commit 分支误预测执行一次全表计数右移衰减，自动跟踪程序阶段切换）。
- 精确输出 12 路事件到 `E36–E47`（详见第四节）。

### 2. 阶段二：H2P Table + Hashed Chunked Perceptron（`H2PBranchPredictorBank`）
- 作为 `ComposedBranchPredictorBank` 中挂在 `Loop/TAGE` 之后的最后一级 bank 组件自动启用（`enableH2PPredictor = true` 时生效）。
- **两级识别与竞争接管状态机**：
  - **Commit 侧 HIT 过滤表**：每 bank `16 sets × 2 ways`（32 项，2-way 组相联），记录高频误预测 PC；当 `misp_cnt >= 4` 时晋升到前端 H2P Cache。
  - **前端 H2P Cache**：默认全局 16 项（双 bank 下每 bank 8 项，`WithH2PAll32` 为全局 32 项 / 每 bank 16 项），寄存器全相联实现，F1 单周期 CAM 命中。
  - **Trial → Resident 竞争晋升与降级**：新晋升表项处于 `Trial` 状态，后台静默训练感知机但不接管预测；每当感知机预测正确而 TAGE 错时 `h2h_ctr += 2`，反之 `-= 2`。达到 `h2h_ctr >= +4` 晋升为 `Resident`（F3 接管预测并屏蔽 TAGE 更新/分配）；若之后模式失效跌至 `h2h_ctr <= -4` 自动降级回 `Trial` 交还 TAGE。
  - **周期衰减与热项保护**：每 2048 个含分支 commit 包对 `misp_cnt` / `misp_score` 右移衰减；Resident 项在救回 TAGE 误预测时提升 `misp_score` 并维持活跃下限，避免被冷门误预测挤出。
- **Hashed Chunked Perceptron 与时序流水**：
  - 每启用一类历史源分配 **4 张权重表**，每张表为 `(entriesPerBank × 32 rows) × 10 bit`（`4-bit generation tag + 6-bit signed weight`）的 `SyncReadMem`，替换表项时仅递增 4-bit `gen` 即可实现 $O(1)$ 懒清零。
  - **F1**：H2P Cache CAM 查表 + 拼装局部历史（含 SLHQ 0 周期旁路）+ 发起权重 SRAM 读。
  - **F2**：接收权重 SRAM 输出 + 浅层有符号加法树求和（最多 12 表 + bias）+ 寄存器锁存 `s3_pred` 与 `s3_train`。
  - **F3**：仅做 **1 级 2:1 Mux**（当 `s3_resident` 为真时覆写 `resp_in.f3(slot).taken`），不增加 F3 关键路径延迟。
  - **Commit 更新（`s0_update → s1_update`）**：两拍 RMW 权重更新 + 1 项写旁路寄存器；仅在误预测或置信度低于训练阈值 `|sum| < theta` 时更新权重。
- **三类历史源与 SLHQ 推测局部历史机制**：
  - **Global History (`G`)**：4 张折叠全局历史表，历史长度 `[6, 14, 30, 62]`（复用 BOOM 现有 `f1_ghist`）。
  - **Path History (`P`)**：在 `GlobalHistory` 中可选携带 `32-bit PHR`（每次 taken CFI 左移 2 bit 并异或 CFI PC 签名），随 FTQ 自动保存和精确回滚；4 张折叠路径表，历史长度 `[6, 12, 20, 32]`。
  - **Local History (`L`)**：仅针对前端 H2P Cache 内的 8/16 个热项维护 `16-bit` 局部历史（4 张表，长度 `[4, 8, 12, 16]`），提供两种严格对照模式：
    - `localSpeculative = false`（**Commit-only LHT**）：仅在 commit 时移位，无推测修复。
    - `localSpeculative = true`（**SLHQ 推测局部历史队列**）：在每 bank 增加 8 项 FIFO（仅记录入队 FTQ 的 H2P 分支的 `ftq_idx, h2p_idx, slot, taken`）；F1 查表时按序扫描 SLHQ 将 in-flight 推测方向 0 周期旁路到 `commitLhist`；Commit（`s0_update`）原子出队并移位 `commitLhist`；分支误预测/重导向时按 `ftqDist(bpd_ptr_d1, ftq_idx)` 1 周期精确回滚，彻底规避“更老的非 H2P 分支误预测冲刷更年轻 H2P 项”的错位风险。
- **TAGE 更新屏蔽（`h2pSuppressTage`）**：
  - 当 `s1_update` 提交的分支在 H2P Cache 中处于 `Resident` 状态时，通过 `suppress_tage_out` 屏蔽 `TageBranchPredictorBank` 对该分支的 provider 更新、mispredict 分配及 `u` 清零，并同步门控 `tage_alloc_attempt`（同时记入 `h2p_suppress_br` / `h2p_suppress_alloc` 计数器）。
  - 在 `WithH2PSuppressOnly` 模式下，表项进入 H2P Cache 即直接置 `resident = true`（不实例化感知机 SRAM），用于单独隔离“屏蔽 H2P 污染 TAGE”这一机制的纯收益。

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
| 9 | `WithH2PAll` | `h2p_all` | **完整版（16 项）**：Global + Local(SLHQ) + Path + 屏蔽 | ✓ | ✓ | ✓ | ✓ | ✓ | 16 | 35 KB (+7.5 KB) |
| 10 | `WithH2PAllNoSuppress` | `h2p_all_nosup` | **消融 B**：完整版但关闭 TAGE 更新屏蔽 | ✓ | ✓ | ✓ | ✓ | ✗ | 16 | 35 KB (+7.5 KB) |
| 11 | `WithH2PAll32` | `h2p_all32` | **容量消融**：完整版扩容至 32 个 H2P 表项 | ✓ | ✓ | ✓ | ✓ | ✓ | 32 | 43 KB (+15.0 KB) |

### 推荐的控制变量实验对比组
1. **论证动机（阶段一）**：跑 `h2p_mon` 对比 `base_tagel` → 确认 IPC 与 MPKI 完全一致，并提取全套 SPEC benchmark 的 `h2p_top{8,16,32}_misp_share`、`h2p_top{16,32}_tage_alloc_att_share`、`h2p_top{16,32}_evict`。
2. **单历史源贡献拆解**：`base_tagel` vs `h2p_sup_only` vs `h2p_g` vs `h2p_p` vs `h2p_l_slhq`。
3. **SLHQ 推测局部历史有效性证明（核心创新点对照）**：`h2p_l_com` vs `h2p_l_slhq`（严格控制变量，仅差 8 项 SLHQ）。
4. **历史源融合增益**：`h2p_g` → `h2p_gp` / `h2p_gl` → `h2p_all`。
5. **TAGE 屏蔽机制消融**：`h2p_all_nosup` vs `h2p_all`（以及 `base_tagel` vs `h2p_sup_only`），同时观察 `tage_alloc_attempt`、`tage_alloc_fail` 和整体 BR MPKI 变化。
6. **H2P Cache 容量敏感度**：`h2p_all`（16 项）vs `h2p_all32`（32 项），结合 `h2p_mon` 测得的 Top-16 vs Top-32 集中度曲线互证。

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
    slhqEntries      = 8,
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

- **Scala 编译与 RTL 综合（`make verilog`）**：全部 13 组配置（Baseline、`WithH2PMonitor`、全部 10 组 `WithH2P*` on `LargeBoomV3Config`，以及单 bank `WithH2PAll_MediumBoomV3Config`）均零错误生成 Verilog。
- **RTL 单元测试（`H2PUnitTest`）**：在 Verilator 下逐拍验证 `H2PConcentrationMonitor`、HIT→H2P Cache 晋升、SLHQ 0 周期旁路与更老包重导向精确回滚、感知机训练、Trial→Resident 晋升、F3 接管覆写、TAGE 更新屏蔽及 Resident→Trial 降级全部通过。
- **全核 Verilator 端到端实测**（通过 `rv64ui-p-beq/jal/jalr`、`rv64uc-p-rvc`、`workload.riscv` 及含 3 路随机噪声分支 + 1 路 11 步局部周期 H2P 分支的 `h2p_bench.riscv`，所有配置退休指令数 `16566` 与校验和 `6596462484250847284` 100% 一致）：

| 配置 | `h2p_bench` Cycles | IPC | `b2_misp` | `tage_alloc_att` | 关键 `E50–E61` 观测 |
| --- | ---: | ---: | ---: | ---: | --- |
| `LargeBoomV3Config` (Baseline) | 15,555 | 1.065 | 746 | 746 | `tage_alloc_t0..t5` 之和 = 746 |
| `WithH2PMonitor_LargeBoomV3Config` | **15,555** | **1.065** | **746** | **746** | 与 Baseline 逐周期一致；`top8/16/32_misp = 547 / 732 / 735`，`top16_att = 732` |
| `WithH2PLocalCommit_LargeBoomV3Config` | 14,682 | 1.128 (+5.9%) | 669 (-77) | 291 | `suppress_alloc=378`（`291+378=669`），`slhq_hit=0` |
| `WithH2PLocalSpec_LargeBoomV3Config` | **13,288** | **1.247 (+17.1%)** | **519 (-227)** | 287 | `suppress_alloc=232`（`287+232=519`），`slhq_hit=3979`，`slhq_squash=925` |
| `WithH2PAll_LargeBoomV3Config` | 14,607 | 1.134 (+6.5%) | 634 (-112) | 168 | `suppress_alloc=466`（`168+466=634`），`slhq_hit=4013`，`slhq_squash=1121` |
