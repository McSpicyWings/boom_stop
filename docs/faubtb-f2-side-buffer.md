# FAuBTB 提前更新与旁表配置指南

本分支（`wpc_faubtb_f2_side_buffer`）支持在同一份 BOOM 代码下通过 Scala Config mixin 一键切换 **原始 `wpc_dev` FAuBTB（`raw`）**、**新版公共 FAuBTB 基线（`B`）** 以及各类 **包级前端重定向覆盖驱动的 F2/F3 提前更新与旁表实验组**，便于服务器端批量生成 Vivado bitstream 对照测试。[早期 F3 提前更新说明](faubtb-early-update.md)

## 1. 参数与 Mixin 总览

在板级 Config 左侧叠加 `WithFAuBTBEarlyUpdate`（或其快捷子类）即可选择具体版本。
- FPGA 工程（使用 `boom_scala` 的 `boom.common` 包）请引用 `boom.common.WithFAuBTB*`；
- Chipyard `boom.v3` 工程请引用 `boom.v3.common.WithFAuBTB*`。

```scala
class WithFAuBTBEarlyUpdate(
  jal: Boolean = false,        // F3 覆盖时提前写直接 JAL 目标
  brTarget: Boolean = false,   // F3 覆盖时提前写 BR 静态目标
  brDir: Boolean = false,      // F3 覆盖时同时写 BR 预测方向（要求 brTarget = true）
  f2: Boolean = false,         // F2 覆盖时用主 BTB 直接目标 + BIM 方向更新 FAuBTB
  jalr: Boolean = false,       // F3 覆盖时写 JALR / RET(RAS) 目标
  bufferEntries: Int = 0,      // 每 bank 旁表项数：0 / 2 / 4（仅启用提前更新时生效）
  raw: Boolean = false         // 启用原始 wpc_dev FAuBTB（与以上任意功能互斥）
)
```

快捷子类：
- `WithFAuBTBRaw` 等价于 `WithFAuBTBEarlyUpdate(raw = true)`
- `WithFAuBTBEarlyT` 等价于 `WithFAuBTBEarlyUpdate(brTarget = true)`
- `WithFAuBTBEarlyF2` 等价于 `WithFAuBTBEarlyUpdate(f2 = true)`
- `WithFAuBTBEarlyF2JT` 等价于 `WithFAuBTBEarlyUpdate(f2 = true, jal = true, brTarget = true, brDir = false)`（即 `F2(Tgt+Dir) + F3(BR+JAL)`）
- `WithFAuBTBEarlyJTD` 等价于 `WithFAuBTBEarlyUpdate(jal = true, brTarget = true, brDir = true)`

约束条件（elaboration 期由 `require` 检查）：
- `raw = true` 不能与任何提前更新开关（`jal`/`brTarget`/`brDir`/`f2`/`jalr`）或非零 `bufferEntries` 同时开启。
- `brDir = true` 必须配合 `brTarget = true`。
- `bufferEntries` 仅支持 `0`、`2`、`4`；仅当至少开启一个提前更新源且 `bufferEntries > 0` 时才生成旁表。
- `f2 = true` 要求预测器组合包含主 BTB；所有提前更新均要求包含 FAuBTB。

## 2. 全版本配置对照表（用于 Vivado 生成 Bitstream）

### 基线组（无 F2/F3 提前更新）

| 实验组 | Config 左侧的 BOOM mixin | 关键参数 | 主表与更新语义 | 推荐 bitstream 命名 |
| --- | --- | --- | --- | --- |
| **raw（原始 `wpc_dev`）** | `new WithFAuBTBRaw` 或 `new WithFAuBTBEarlyUpdate(raw = true)` | `raw=T` | 与 `wpc_dev` 原版完全一致：仅 `is_br`/`tag`/`ctr`，无 `entry_valid`、无偏移越界检查；提交时使用 FTQ 带回的预测期 `write_way` 与 `meta.hits`（可能出现同 PC 占多表项） | `faubtb-raw.bit` |
| **B（新版公共基线）** | 不加 mixin（使用原板级 Config）或 `new WithFAuBTBEarlyUpdate()` | 全 `false`, `buf=0` | 仅提交更新（无 F2/F3 提前更新）；无 `target_valid`（NT 提交与 F1 `ghist` 行为和 `raw` 一致）；改为 `entry_valid` + 提交时查当前表 `groupHits` 选路（消除同 PC 多表项）+ 按当前表命中训练 `ctr` + 越界 taken 保护 | `faubtb-B.bit` |

### 非旁表实验组（`bufferEntries = 0`，均基于新版主表 + 包级前端重定向覆盖触发）

| 实验组 | Config 左侧的 BOOM mixin | `f2` | `jal` | `brTarget` | `brDir` | `jalr` | 更新内容摘要 | 推荐 bitstream 命名 |
| --- | --- | :---: | :---: | :---: | :---: | :---: | --- | --- |
| **F2** | `new WithFAuBTBEarlyF2` 或 `new WithFAuBTBEarlyUpdate(f2 = true)` | T | F | F | F | F | 仅 F2 覆盖（`BSRC_2`）时写主 BTB 直接 BR/JAL 目标及 BIM 方向（含取消 F1 Taken BR），下次 F1 直接预测 Taken/NT | `faubtb-f2.bit` |
| **T** | `new WithFAuBTBEarlyT` 或 `new WithFAuBTBEarlyUpdate(brTarget = true)` | F | F | T | F | F | 仅 F3 覆盖（`BSRC_3`）时写 BR 预译码静态目标（不写方向） | `faubtb-T.bit` |
| **F2+BR** | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true)` | T | F | T | F | F | F2 覆盖（目标+方向）+ F3 覆盖 BR 静态目标 | `faubtb-f2-br.bit` |
| **F2+JT（`F2(Tgt+Dir) + F3(BR+JAL)`）** | `new WithFAuBTBEarlyF2JT` 或 `new WithFAuBTBEarlyUpdate(f2 = true, jal = true, brTarget = true)` | T | T | T | F | F | **推荐稳定组合**：F2 覆盖（主 BTB 直接目标+BIM 方向）+ F3 覆盖（仅 BR 与直接 JAL 静态目标；不写 F3 历史相关方向与动态 JALR/RET） | `faubtb-f2-jt.bit` |
| **JT** | `new WithFAuBTBEarlyUpdate(jal = true, brTarget = true)` | F | T | T | F | F | F3 覆盖时写直接 JAL + BR 静态目标（不写 BR 方向） | `faubtb-JT.bit` |
| **JTD** | `new WithFAuBTBEarlyJTD` 或 `new WithFAuBTBEarlyUpdate(jal = true, brTarget = true, brDir = true)` | F | T | T | T | F | F3 覆盖时写直接 JAL + BR 静态目标 + F3 BR 方向覆盖 | `faubtb-JTD.bit` |
| **F2+JTD** | `new WithFAuBTBEarlyUpdate(f2 = true, jal = true, brTarget = true, brDir = true)` | T | T | T | T | F | F2 覆盖（直接目标+BIM 方向）+ F3 覆盖（JAL+BR 目标+TAGE/Loop 方向） | `faubtb-f2-jtd.bit` |
| **JALR** | `new WithFAuBTBEarlyUpdate(jalr = true)` | F | F | F | F | T | 仅 F3 覆盖时写 JALR（BPD 目标）与 RET（有效 RAS 栈顶） | `faubtb-jalr.bit` |
| **BR+JALR** | `new WithFAuBTBEarlyUpdate(brTarget = true, jalr = true)` | F | F | T | F | T | F3 覆盖时写 BR 静态目标 + JALR/RET 目标 | `faubtb-br-jalr.bit` |
| **ALL/0** | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, jalr = true, bufferEntries = 0)` | T | F | T | F | T | F2 + F3 BR + F3 JALR，关闭旁表（作旁表对照基线） | `faubtb-f2-br-jalr-buf0.bit` |

### 旁表实验组（`bufferEntries = 2 / 4`）

| 实验组 | Config 左侧的 BOOM mixin | 关键参数 | 说明 | 推荐 bitstream 命名 |
| --- | --- | --- | --- | --- |
| **BR/4** | `new WithFAuBTBEarlyUpdate(brTarget = true, bufferEntries = 4)` | `brTarget=T, buf=4` | T + 每 bank 4 项冲突旁表 | `faubtb-br-buf4.bit` |
| **ALL/2** | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, jalr = true, bufferEntries = 2)` | `f2=T, brTarget=T, jalr=T, buf=2` | ALL + 每 bank 2 项冲突旁表 | `faubtb-f2-br-jalr-buf2.bit` |
| **ALL/4** | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, jalr = true, bufferEntries = 4)` | `f2=T, brTarget=T, jalr=T, buf=4` | ALL + 每 bank 4 项冲突旁表 | `faubtb-f2-br-jalr-buf4.bit` |

## 3. Vivado 生成 Bitstream 操作指引

### 板级 Config 声明示例

基于现有板级配置 `ExistingFpgaConfig`，在板级 Scala 工程中为每个待测版本声明具名 Config（若工程使用 `boom.v3` 包，将 `boom.common` 替换为 `boom.v3.common`）：

```scala
// 1. 原始 wpc_dev FAuBTB 对照组
class FAuBTBRawFpgaConfig extends Config(
  new boom.common.WithFAuBTBRaw ++
  new ExistingFpgaConfig
)

// 2. 新版公共 FAuBTB 基线组（不叠加任何提前更新）
class FAuBTBBaseFpgaConfig extends Config(
  new ExistingFpgaConfig
)

// 3. F2 包级覆盖（含 BR 方向）
class FAuBTBF2FpgaConfig extends Config(
  new boom.common.WithFAuBTBEarlyF2 ++
  new ExistingFpgaConfig
)

// 4. F2(Tgt+Dir) + F3(BR+JAL)（推荐稳定组合：F2 直接目标+BIM 方向 + F3 BR/JAL 静态目标）
class FAuBTBF2JTFpgaConfig extends Config(
  new boom.common.WithFAuBTBEarlyF2JT ++
  new ExistingFpgaConfig
)

// 5. F3 包级覆盖（JTD：JAL + BR 目标 + BR 方向）
class FAuBTBJTDFpgaConfig extends Config(
  new boom.common.WithFAuBTBEarlyJTD ++
  new ExistingFpgaConfig
)

// 6. F2 + F3 全开示例（无旁表）
class FAuBTBF2JTDFpgaConfig extends Config(
  new boom.common.WithFAuBTBEarlyUpdate(f2 = true, jal = true, brTarget = true, brDir = true) ++
  new ExistingFpgaConfig
)
```

### 为什么推荐 `F2(Tgt+Dir) + F3(BR+JAL)`（`WithFAuBTBEarlyF2JT`）

- **F1（FAuBTB）与 F2（BIM/主 BTB）同属无历史、仅按 PC 索引的结构**：
  - FAuBTB 为 16 路全相联（`nWays = 16`），以取指块索引 `s1_idx` 匹配 tag，每条静态指令保存 1 份 13-bit 目标偏移与 2-bit 方向计数器 `ctr`；
  - BIM 为 2048 行直接映射（`SyncReadMem(2048, Vec(bankWidth, UInt(2.W)))`），仅按 `s0_idx` 索引，同一静态 PC 表项位置恒定；
  - 主 BTB 为 128 组 2 路组相联（`nSets = 128, nWays = 2`），仅按 `s0_idx` 选组与匹配 tag，同一静态 PC 始终落入同一组与槽位（不考虑组内路替换），且 BR 与直接 JAL 目标为静态偏移。
  - 因此 F2 覆盖时将主 BTB 直接目标与 BIM 方向写入 FAuBTB，在寻址粒度上完全匹配、状态稳定。
- **F3 必须区分“静态目标”与“历史/上下文相关预测”**：
  - TAGE 将 PC 与 6 档折叠全局历史（2/4/8/16/32/64 位）异或寻址，LOOP 依赖动态推测迭代计数 `s_cnt`，同一静态分支在不同上下文下方向不同，直接覆写无历史的 FAuBTB 易引起方向抖动；
  - 间接跳转 JALR / RET 目标随寄存器值或调用点变化，写入单目标 FAuBTB 同样易产生多态目标抖动；
  - 而 F3 预译码产生的 BR 与直接 JAL 目标仅由 PC 和指令编码静态决定，写入 FAuBTB 安全无抖动。
- `WithFAuBTBEarlyF2JT` 仅吸收 **F2 的 PC 索引直接目标+BIM 方向** 与 **F3 的静态 BR/JAL 目标**，避免引入历史相关方向与多态间接目标抖动。

### 建议的实验对照维度

为所有待测组分别用对应的 Scala Config 重新生成 Verilog，再走 Vivado 综合、实现并生成 bitstream，并随产物记录 **BOOM 提交号、板级 Config 名、Vivado 时序裕量（WNS/TNS）和目标时钟频率**：

1. **`raw → B`**：单独量化“新版提交选路（消除同 PC 多表项）+ 当前表计数训练 + 越界保护”本身带来的 IPC 与面积/时序差异。
2. **`B → F2 / T / F2+BR / F2+JT / JT / JTD / F2+JTD / ALL/0`**：在完全相同的主表结构下，干净剥离“包级前端重定向覆盖驱动提前更新”的净收益（重点对照 `F2 → F2+BR → F2+JT` 验证补齐 F3 静态 JAL 目标的增量）。
3. **`raw → 各实验组`**：评估端到端相对原始 `wpc_dev` 的总收益。
4. **`ALL/0 → ALL/2 → ALL/4`（或 `T → BR/4`）**：固定写入源后，评估旁表保护与容量的收益。

## 4. 候选来源和写入时序

- **raw** 完全沿用 `wpc_dev` 原版 FAuBTB：仅在 ROB 提交时写回，按预测阶段经 FTQ 带回的 `write_way` 和 `meta.hits` 写入，不启用任何 F2/F3 提前更新或旁表。
- **F2** 仅在非重放取指包进入 F3 且发生包级前端重定向覆盖（`s2_fsrc === BSRC_2`）时发出提前写入。候选来自同一取指包 `f2Active` 前缀内的两类槽位：一是 F2 主 BTB 命中经过提交训练的 BR 或直接 JAL 目标（核对训练时的 tag、指令类型以及扩展目标的完整索引/way/槽位，BTB 快速修复会清除填充资格），二是主 BTB 未提供直接目标但 F2 取消了 F1 预测 Taken 的 BR。F2 同时携带 BIM 预测方向（写入 `early_dir_valid`/`early_taken`），使 F2 覆盖 Taken BR 后，下一次 F1 取指即可直接预测 Taken。
- **F3** 仅在 F4 接收有效取指包且发生包级前端重定向覆盖（`f3_fetch_bundle.fsrc === BSRC_3`）时按指令类型取候选。BR 和 JAL 使用预译码静态目标，普通 JALR 要有有效的 BPD 目标，启用 RAS 时返回指令使用同包已知有效的 RAS 栈顶（栈顶有效性随 FTQ 恢复）。F3 可选的 BR 方向来自同包 BPD 响应。由于 F3 重定向时会拉高 `f2_clear`，同拍 F2 不会接受新包，两者天然互斥。
- 提前请求按取指包 PC 映射到物理 bank，各 bank 有独立写入选择。F2 或 F3 接收后寄存一级，再写入。写入拍的优先级依次为真实提交、已验证的旁表晋升、提前请求。同 bank 的低优先级提前请求在碰撞时丢弃，待晋升项保留到后续可用写入拍。
- 目标须为偶地址，且目标相对该 bank 槽 PC 的偏移须能以 FAuBTB 的有符号偏移编码表示。新版 FAuBTB 主表不保留 `target_valid`，提交 NT 分支时与原版 `wpc_dev` 一致写入 `entry_valid`/`is_br`/`ctr`，保持基线 B 的 F1 `ghist` 行为与原版一致；越界的 taken 提交不再写入截断偏移（若同 tag 已存在则置无效）。BR 的提交更新继续训练主表的 2-bit 方向计数器并清除 `early_dir_valid`。

## 5. 旁表如何保护主表

每个物理 bank 有 `bufferEntries` 个 tag 组。一个 tag 组可保留同一取指块各槽的候选。提前请求先在主表的同 tag 组或空槽写入，发生不同 tag 的槽冲突时，只把冲突槽送到旁表。旁表按同 tag、空项、轮转替换的顺序选择位置。

F1 先取主表有效目标，缺项时才可从旁表同 tag、同槽取得目标。该槽被 F1 使用，并且同包到 F2 仍在有效前缀内、成功进入下一级时，才记录一次验证。写入前核对旁表内容与 F1 快照一致。验证按槽进行，一个槽命中不会批准同组其它槽晋升。被验证的槽等到 bank 写口可用时按正常选路晋升，此时允许替换其它 tag。

全局前端冲刷取消在途请求和待晋升状态，清除 BR 临时方向覆盖，保留已存目标。真实 taken 提交和相应槽位的 BTB 快速修复会撤销同槽旁表候选。真实 NT 提交可保留同槽 BR 的已知 taken 目标，方向由主表提交计数器接管。

## 6. 验证与复现

本机使用 Chipyard 1.13.0、`LargeBoomV3Config` / `MediumBoomV3Config` 和 Verilator 5.030。板上继续用现有读计数器程序读取 E0–E63，配对运行时使用相同切片和采样窗口。

- 历史构建与复现脚本位于 `analysis/1128-faubtb-update/`（可用 `FAUBTB_V3_BASELINE` 指定 v3 基线，`FAUBTB_WORK_DIR` 指定临时构建目录）。
- 本次新增 `raw` 与包级覆盖更新后，已在 Verilator 5.030 下通过：
  - 定向 RTL 单元测试：`raw`、`base (B)`、`f2`、`t`、`jtd`、`side2`；
  - 整核 BOOM Verilator 仿真（`rv64ui-p-beq`、`rv64ui-p-jal`、`rv64ui-p-jalr`、`rv64uc-p-rvc` 及裸机定向负载）：`WithFAuBTBRaw`、`LargeBoomV3Config (B)`、`WithFAuBTBEarlyF2`、`ALL/0`、`WithFAuBTBEarlyJTD` 及单 bank `MediumBoomV3Config + WithFAuBTBEarlyF2`。
