# FAuBTB 的 F2 提前填充与旁表

`wpc_faubtb_early_update` 上的 `T` 只启用 F3 的 BR 静态目标提前填充。`wpc_faubtb_f2_side_buffer` 从 `T` 派生，增加 F2 直接目标提前填充、F3 JALR 目标提前填充和可选旁表。对照组 B 使用原板级配置及同一分支的公共 FAuBTB 实现。[原 F3 提前更新说明](faubtb-early-update.md)

## 配置

将一个 `WithFAuBTBEarlyUpdate` mixin 放在板级 Config 左侧，使用命名参数组合所需功能。各布尔参数默认关闭，`bufferEntries` 默认为 `0`。工程使用 `boom.v3` 包时，对应的 mixin 位于 `boom.v3.common`。

| 实验组 | Config 左侧的 BOOM mixin |
| --- | --- |
| B | 使用原板级 Config |
| T · F3 仅 BR 静态目标 | `new WithFAuBTBEarlyT` 或 `new WithFAuBTBEarlyUpdate(brTarget = true)` |
| F2 仅直接目标 | `new WithFAuBTBEarlyF2` 或 `new WithFAuBTBEarlyUpdate(f2 = true)` |
| F2 直接目标 + F3 BR 静态目标 | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true)` |
| F3 仅 JALR 目标 | `new WithFAuBTBEarlyUpdate(jalr = true)` |
| F3 BR + JALR 目标 | `new WithFAuBTBEarlyUpdate(brTarget = true, jalr = true)` |
| F2 直接目标 + F3 BR、JALR + 旁表关闭 | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, jalr = true, bufferEntries = 0)` |
| F2 直接目标 + F3 BR、JALR + 每 bank 2 项旁表 | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, jalr = true, bufferEntries = 2)` |
| F2 直接目标 + F3 BR、JALR + 每 bank 4 项旁表 | `new WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, jalr = true, bufferEntries = 4)` |
| F3 仅 BR + 每 bank 4 项旁表 | `new WithFAuBTBEarlyUpdate(brTarget = true, bufferEntries = 4)` |
| JT · F3 JAL + BR 静态目标 | `new WithFAuBTBEarlyUpdate(jal = true, brTarget = true)` |
| JTD · JT + F3 BR 方向覆盖 | `new WithFAuBTBEarlyJTD` 或 `new WithFAuBTBEarlyUpdate(jal = true, brTarget = true, brDir = true)` |

`jal` 控制 F3 的直接 JAL，`jalr` 控制 F3 的间接跳转和返回，两者可独立启用。`brDir` 需要 `brTarget = true`。`bufferEntries` 可取 `0`、`2` 或 `4`，并可与任一提前写入源组合。取非零值且至少启用一个提前写入源时，才生成旁表。F2 需要预测器组合含主 BTB，任一提前写入都需要 FAuBTB。

例如，基于现有 `ExistingFpgaConfig` 构建 `F2 + T` 与 2 项旁表，可以在板级工程中声明以下 Config 并选择 `FAuBTBF2TBuffer2FpgaConfig`。

```scala
class FAuBTBF2TBuffer2FpgaConfig extends Config(
  new boom.v3.common.WithFAuBTBEarlyUpdate(f2 = true, brTarget = true, bufferEntries = 2) ++
  new ExistingFpgaConfig
)
```

### 服务器端生成旁表对照 bitstream


为所有组分别定义具名板级 Config，每组都用对应的 Scala Config 重新生成 Verilog，再综合、实现并生成 bitstream。比如，产物可分别命名为 `faubtb-f2-br-jalr-buffer0.bit`、`faubtb-f2-br-jalr-buffer2.bit` 和 `faubtb-f2-br-jalr-buffer4.bit`。随产物记录 BOOM 提交号、板级 Config 名和 Vivado 时序结果。

用 0 项组作旁表基线。`0 → 2` 和 `0 → 4` 分别衡量两种容量下开启旁表的收益，`2 → 4` 衡量增加容量的收益。

## 候选来源和写入时序

- **F2** 仅在非重放取指包进入 F3 且发生包级前端重定向覆盖（`s2_fsrc === BSRC_2`）时发出提前写入。候选来自同一取指包 `f2Active` 前缀内的两类槽位：一是 F2 主 BTB 命中经过提交训练的 BR 或直接 JAL 目标（核对训练时的 tag、指令类型以及扩展目标的完整索引/way/槽位，BTB 快速修复会清除填充资格），二是主 BTB 未提供直接目标但 F2 取消了 F1 预测 Taken 的 BR。F2 同时携带 BIM 预测方向（写入 `early_dir_valid`/`early_taken`），使 F2 覆盖 Taken BR 后，下一次 F1 取指即可直接预测 Taken。
- **F3** 仅在 F4 接收有效取指包且发生包级前端重定向覆盖（`f3_fetch_bundle.fsrc === BSRC_3`）时按指令类型取候选。BR 和 JAL 使用预译码静态目标，普通 JALR 要有有效的 BPD 目标，启用 RAS 时返回指令使用同包已知有效的 RAS 栈顶（栈顶有效性随 FTQ 恢复）。F3 可选的 BR 方向来自同包 BPD 响应。由于 F3 重定向时会拉高 `f2_clear`，同拍 F2 不会接受新包，两者天然互斥。
- 提前请求按取指包 PC 映射到物理 bank，各 bank 有独立写入选择。F2 或 F3 接收后寄存一级，再写入。写入拍的优先级依次为真实提交、已验证的旁表晋升、提前请求。同 bank 的低优先级提前请求在碰撞时丢弃，待晋升项保留到后续可用写入拍。
- 目标须为偶地址，且目标相对该 bank 槽 PC 的偏移须能以 FAuBTB 的有符号偏移编码表示。FAuBTB 主表不保留 `target_valid`，提交 NT 分支时与原版 `wpc_dev` 一致写入 `entry_valid`/`is_br`/`ctr`，保持基线 B 的 F1 `ghist` 行为与原版一致；越界的 taken 提交不再写入截断偏移（若同 tag 已存在则置无效）。BR 的提交更新继续训练主表的 2-bit 方向计数器并清除 `early_dir_valid`。

## 旁表如何保护主表

每个物理 bank 有 `bufferEntries` 个 tag 组。一个 tag 组可保留同一取指块各槽的候选。提前请求先在主表的同 tag 组或空槽写入，发生不同 tag 的槽冲突时，只把冲突槽送到旁表。旁表按同 tag、空项、轮转替换的顺序选择位置。

F1 先取主表有效目标，缺项时才可从旁表同 tag、同槽取得目标。该槽被 F1 使用，并且同包到 F2 仍在有效前缀内、成功进入下一级时，才记录一次验证。写入前核对旁表内容与 F1 快照一致。验证按槽进行，一个槽命中不会批准同组其它槽晋升。被验证的槽等到 bank 写口可用时按正常选路晋升，此时允许替换其它 tag。

全局前端冲刷取消在途请求和待晋升状态，清除 BR 临时方向覆盖，保留已存目标。真实 taken 提交和相应槽位的 BTB 快速修复会撤销同槽旁表候选。真实 NT 提交可保留同槽 BR 的已知 taken 目标，方向由主表提交计数器接管。

## 验证与复现

本机使用 Chipyard 1.13.0、`LargeBoomV3Config` 和 Verilator 5.030。构建脚本把两条分支的差异应用到同版本 v3 的临时副本。可用 `FAUBTB_V3_BASELINE` 指定 v3 基线，`FAUBTB_WORK_DIR` 指定临时构建目录。板上继续用现有读计数器程序读取 E0–E63，配对运行时使用相同切片和采样窗口。

`T` 与 `F2 + F3 BR + F3 JALR + 2 项旁表` 都生成了整核 simulator，并通过 BEQ、JAL、JALR、RVC 和裸机定向负载。裸机负载的退休指令数均为 15,502，校验值均为 4,615。`T` 的窗口为 27,841 核周期，组合版为 27,836 核周期。板上 SPEC 切片和时钟频率需用实际 bitstream 测量。[T 负载](../analysis/1128-faubtb-update/T-workload.log) · [组合版负载](../analysis/1128-faubtb-update/combined-workload.log)

F2-only、F3 JALR-only、F3 BR 加 4 项旁表均生成整核 RTL。定向回归覆盖了直接目标类型、tag 与扩展目标所有权、BTB 修复、同 tag 与空槽写入、满槽保护、已接受需求晋升、冲刷、提交优先和每槽独立验证。旧 F3 路径的方向、偏移和双 bank 回归也通过。[F2](../analysis/1128-faubtb-update/unit-f2.log) · [2 项旁表](../analysis/1128-faubtb-update/unit-side2.log) · [4 项旁表](../analysis/1128-faubtb-update/unit-side4.log) · [旧 F3](../analysis/1128-faubtb-update/unit-legacy-f3.log)

```bash
results=/root/project/boom_stop/analysis/1128-faubtb-update
bash "$results/build.sh" T
bash "$results/build.sh" new
bash "$results/build.sh" new rtl WithFAuBTBEarlyF2
bash "$results/build.sh" new rtl WithFAuBTBTestJALROnly
bash "$results/build.sh" new rtl WithFAuBTBTestBR4
bash "$results/unit.sh"
bash "$results/run.sh"
```
