package boom.ifu

import chisel3._
import chisel3.util._

import freechips.rocketchip.config.{Field, Parameters}

import boom.common._
import boom.util.{WrapInc}

import scala.math.min

/**
 * Per-bank H2P speculative local history info carried from F3 through F4 into FTQ enqueue.
 */
class H2PSlhqFetchInfo(implicit p: Parameters) extends BoomBundle()(p)
  with HasBoomFrontendParameters
{
  val entriesPerBank = (h2pEntries / nBanks) max 4
  val valid   = Bool()
  val h2p_idx = UInt(log2Ceil(entriesPerBank).W)
  val gen     = UInt(4.W)
  val slot    = UInt(log2Ceil(bankWidth).W)
  val taken   = Bool()
}

class H2PSlhqBankEnq(implicit p: Parameters) extends BoomBundle()(p)
  with HasBoomFrontendParameters
{
  val ftq_idx = UInt(log2Ceil(ftqSz).W)
  val info    = new H2PSlhqFetchInfo
}

class H2PSlhqEnq(implicit p: Parameters) extends BoomBundle()(p)
  with HasBoomFrontendParameters
{
  val ftq_idx = UInt(log2Ceil(ftqSz).W)
  val banks   = Vec(nBanks, new H2PSlhqFetchInfo)
}

class H2PRedirectCfi(implicit p: Parameters) extends BoomBundle()(p)
  with HasBoomFrontendParameters
{
  val mispredict = Bool()
  val taken      = Bool()
  val start_bank = UInt(1.W)
  val cfi_idx    = UInt(log2Ceil(fetchWidth).W)
}

class H2PSlhqRedirect(implicit p: Parameters) extends BoomBundle()(p)
  with HasBoomFrontendParameters
{
  val flush_all        = Bool()
  val redirect_valid   = Bool()
  val redirect_ftq_idx = UInt(log2Ceil(ftqSz).W)
  val bpd_ptr_d1       = UInt(log2Ceil(ftqSz).W)
  val cfi              = new H2PRedirectCfi
}

/**
 * Commit-time bank-partitioned dynamic heavy-hitter coverage monitor (Part 1 verification mode).
 * Runs at BranchPredictor top level with ZERO effect on predictions.
 *
 * Statistical scope:
 *   Tracks dynamic K-entry (K = 8, 16, 32, partitioned as K/nBanks per physical bank to match
 *   H2PBranchPredictorBank's banked capacity) Misra-Gries decay-on-miss tables with periodic
 *   halving every 4096 BR mispredictions. This measures dynamic working-set coverage, eviction
 *   churn, and TAGE allocation pressure of a K-entry hardware table (NOT whole-program static
 *   offline Top-K histogram).
 *
 * Outputs 12 exact event counts mapped to E36-E47 (BOOM v3: E50-E61):
 *   0: top8_misp        (E36)   6: top16_evict          (E42)
 *   1: top16_misp       (E37)   7: top32_evict          (E43)
 *   2: top32_misp       (E38)   8: top16_tage_alloc_att (E44)
 *   3: top8_br          (E39)   9: top16_tage_alloc_fail(E45)
 *   4: top16_br         (E40)  10: top32_tage_alloc_att (E46)
 *   5: top32_br         (E41)  11: top32_tage_alloc_fail(E47)
 */
class H2PConcentrationMonitor(implicit p: Parameters) extends BoomModule()(p)
  with HasBoomFrontendParameters
{
  val io = IO(new Bundle {
    val update             = Input(Valid(new BranchPredictionUpdate))
    val tage_alloc_attempt = Input(Bool())
    val tage_alloc_fail    = Input(Bool())
    val cnts               = Output(Vec(12, UInt(4.W)))
  })

  val bankTagSz = vaddrBitsExtended - log2Ceil(bankBytes)

  class HHEntry extends Bundle {
    val valid  = Bool()
    val bankPc = UInt(bankTagSz.W)
    val slot   = UInt(log2Ceil(bankWidth).W)
    val cnt    = UInt(16.W)
  }

  val s1_update = RegNext(io.update)
  val s1_commit = s1_update.valid && s1_update.bits.is_commit_update
  val s1_is_misp_br = s1_commit && s1_update.bits.cfi_idx.valid &&
    s1_update.bits.cfi_is_br && s1_update.bits.cfi_mispredicted

  val pcA = bankAlign(s1_update.bits.pc)(vaddrBitsExtended - 1, log2Ceil(bankBytes))
  val pcB = if (nBanks == 2) nextBank(s1_update.bits.pc)(vaddrBitsExtended - 1, log2Ceil(bankBytes)) else pcA
  val hasB = if (nBanks == 2) !mayNotBeDualBanked(s1_update.bits.pc) else false.B

  val mispInSecond = if (nBanks == 2) s1_update.bits.cfi_idx.bits >= bankWidth.U else false.B
  val mispBankPc   = Mux(mispInSecond, pcB, pcA)
  val mispSlot     = s1_update.bits.cfi_idx.bits(log2Ceil(bankWidth) - 1, 0)

  val brMaskA = s1_update.bits.br_mask(bankWidth - 1, 0)
  val brMaskB = if (nBanks == 2) s1_update.bits.br_mask(fetchWidth - 1, bankWidth) else 0.U(bankWidth.W)

  // Periodic halving every 4096 BR mispredictions to stay phase-responsive over 200M-inst windows.
  val decayCtr  = RegInit(0.U(12.W))
  val doDecay   = s1_is_misp_br && (decayCtr === 4095.U)
  when (s1_is_misp_br) { decayCtr := decayCtr + 1.U }

  def buildTable(nEntries: Int): (Bool, UInt, Bool) = {
    val perBank = nEntries / nBanks
    require(perBank >= 2 && perBank * nBanks == nEntries)

    val bankA    = if (nBanks == 2) pcA(0) else 0.U(1.W)
    val bankB    = if (nBanks == 2) pcB(0) else 0.U(1.W)
    val mispBank = if (nBanks == 2) mispBankPc(0) else 0.U(1.W)

    val bankResults = (0 until nBanks).map { b =>
      val tbl = RegInit(VecInit(Seq.fill(perBank)(0.U.asTypeOf(new HHEntry))))

      val execHits = VecInit((0 until perBank).map { e =>
        val hitA = tbl(e).valid && (bankA === b.U) && (tbl(e).bankPc === pcA) && brMaskA(tbl(e).slot)
        val hitB = hasB && tbl(e).valid && (bankB === b.U) && (tbl(e).bankPc === pcB) && brMaskB(tbl(e).slot)
        hitA || hitB
      })
      val execCount = Mux(s1_commit, PopCount(execHits.asUInt), 0.U(4.W))

      val mispForBank = s1_is_misp_br && (if (nBanks == 1) true.B else (mispBank === b.U))
      val mispHitOh = VecInit((0 until perBank).map { e =>
        tbl(e).valid && (tbl(e).bankPc === mispBankPc) && (tbl(e).slot === mispSlot)
      })
      val mispHit    = mispForBank && mispHitOh.asUInt.orR
      val mispHitIdx = PriorityEncoder(mispHitOh)

      val emptyOh = VecInit((0 until perBank).map { e => !tbl(e).valid || (tbl(e).cnt === 0.U) })
      val hasEmpty = emptyOh.asUInt.orR
      val emptyIdx = PriorityEncoder(emptyOh)

      // Find minimum-count entry for Misra-Gries decay-on-miss.
      val minPair = (0 until perBank).map(e => (tbl(e).cnt, e.U(log2Ceil(perBank).W))).reduce { (a, bPair) =>
        val aSmaller = a._1 <= bPair._1
        (Mux(aSmaller, a._1, bPair._1), Mux(aSmaller, a._2, bPair._2))
      }
      val minIdx = minPair._2

      val evicted = WireInit(false.B)

      when (doDecay) {
        for (e <- 0 until perBank) {
          tbl(e).cnt := tbl(e).cnt >> 1
        }
      }

      when (mispForBank) {
        when (mispHit) {
          val baseCnt = Mux(doDecay, tbl(mispHitIdx).cnt >> 1, tbl(mispHitIdx).cnt)
          tbl(mispHitIdx).cnt := Mux(baseCnt === 0xffff.U, 0xffff.U, baseCnt + 1.U)
        }.elsewhen (hasEmpty) {
          evicted := tbl(emptyIdx).valid
          tbl(emptyIdx).valid  := true.B
          tbl(emptyIdx).bankPc := mispBankPc
          tbl(emptyIdx).slot   := mispSlot
          tbl(emptyIdx).cnt    := 1.U
        }.otherwise {
          val baseMin = Mux(doDecay, tbl(minIdx).cnt >> 1, tbl(minIdx).cnt)
          tbl(minIdx).cnt := Mux(baseMin === 0.U, 0.U, baseMin - 1.U)
        }
      }

      (mispHit, execCount(3, 0), evicted)
    }

    val totalMisp  = bankResults.map(_._1).reduce(_ || _)
    val totalExec  = bankResults.map(_._2).reduce(_ + _)
    val totalEvict = bankResults.map(_._3).reduce(_ || _)
    (totalMisp, totalExec, totalEvict)
  }

  val (misp8,  exec8,  _)       = buildTable(8)
  val (misp16, exec16, evict16) = buildTable(16)
  val (misp32, exec32, evict32) = buildTable(32)

  io.cnts(0)  := misp8.asUInt
  io.cnts(1)  := misp16.asUInt
  io.cnts(2)  := misp32.asUInt
  io.cnts(3)  := exec8
  io.cnts(4)  := exec16
  io.cnts(5)  := exec32
  io.cnts(6)  := evict16.asUInt
  io.cnts(7)  := evict32.asUInt
  io.cnts(8)  := (misp16 && io.tage_alloc_attempt).asUInt
  io.cnts(9)  := (misp16 && io.tage_alloc_fail).asUInt
  io.cnts(10) := (misp32 && io.tage_alloc_attempt).asUInt
  io.cnts(11) := (misp32 && io.tage_alloc_fail).asUInt
}

/**
 * Per-bank H2P Identification Table (commit-side) + H2P Cache (frontend F1) +
 * Hashed Chunked Perceptron (F1->F2 read, F2 adder tree, F3 override) +
 * optional SLHQ Speculative Local History + TAGE Update Suppression.
 *
 * Diagnostic counters mapped to E36-E47 (summed across banks):
 *   0: h2p_com_hit             (E36)   6: h2p_tage_suppress_alloc (E42)
 *   1: h2p_com_resident        (E37)   7: h2p_promote_hit_to_cache(E43)
 *   2: h2p_com_misp_resident   (E38)   8: h2p_promote_resident    (E44)
 *   3: h2p_perc_win            (E39)   9: h2p_demote_resident     (E45)
 *   4: h2p_tage_win            (E40)  10: h2p_slhq_hit            (E46)
 *   5: h2p_tage_suppress_br    (E41)  11: h2p_slhq_squash         (E47)
 */
class H2PBranchPredictorBank(bankId: Int = 0)(implicit p: Parameters) extends BranchPredictorBank()(p)
{
  val entriesPerBank = (h2pEntries / nBanks) max 4
  val h2pIdxSz       = log2Ceil(entriesPerBank)
  val tagSz          = vaddrBitsExtended - log2Ceil(fetchWidth) - 1
  val slotSz         = log2Ceil(bankWidth)

  // Commit-side HIT filter: 2-way set-associative, 4x H2P cache capacity.
  val hitNSets  = (entriesPerBank * 2) max 8
  val hitNWays  = 2
  val hitTagSz  = 12

  val usePerceptron = !h2pSuppressOnly
  val weightBits    = 6
  val genBits       = 4
  val rowIdxBits    = 5
  val rowsPerEntry  = 1 << rowIdxBits
  val totalRows     = entriesPerBank * rowsPerEntry
  val addrBits      = log2Ceil(totalRows)
  require(h2pIdxSz + rowIdxBits == addrBits)

  val globalLens = if (h2pUseGlobal) Seq(4, 12, 28, 64).map(l => min(l, globalHistoryLength)) else Nil
  val localLens  = if (h2pUseLocal)  Seq(4, 8, 12, 16).map(l => min(l, h2pLocalLength)) else Nil
  val pathLens   = if (h2pUsePath)   Seq(6, 12, 20, 32).map(l => min(l, h2pPathLength)) else Nil
  val nTables    = globalLens.size + localLens.size + pathLens.size
  val trainTheta = (2 * nTables + 6).S

  def foldBits(bits: UInt, len: Int, outWidth: Int): UInt = {
    val res = Wire(UInt(outWidth.W))
    if (len <= outWidth) {
      res := bits(len - 1, 0).pad(outWidth)
    } else {
      val nChunks = (len + outWidth - 1) / outWidth
      val chunks = (0 until nChunks).map { c =>
        val lo = c * outWidth
        val hi = min(lo + outWidth, len) - 1
        bits(hi, lo).pad(outWidth)
      }
      res := chunks.reduce(_ ^ _)
    }
    require(res.getWidth == outWidth)
    res
  }

  def makeAddr(entryIdx: UInt, rowHash: UInt): UInt = {
    val a = Cat(entryIdx(h2pIdxSz - 1, 0), rowHash(rowIdxBits - 1, 0))
    require(a.getWidth == addrBits)
    a
  }

  def satWeight(w: SInt, taken: Bool): SInt = {
    val maxW = ((1 << (weightBits - 1)) - 1).S(weightBits.W)
    val minW = (-(1 << (weightBits - 1))).S(weightBits.W)
    Mux(taken, Mux(w === maxW, maxW, w + 1.S), Mux(w === minW, minW, w - 1.S))
  }

  def satH2H(v: SInt, delta: SInt): SInt = {
    val sum = v.pad(7) + delta.pad(7)
    Mux(sum > 31.S, 31.S(6.W), Mux(sum < (-32).S, (-32).S(6.W), sum(5, 0).asSInt))
  }

  def decaySInt6(v: SInt): SInt = {
    Mux(v === (-1).S, 0.S(6.W), (v >> 1).asSInt.pad(6))
  }

  class HitEntry extends Bundle {
    val valid    = Bool()
    val tag      = UInt(hitTagSz.W)
    val misp_cnt = UInt(4.W)
  }

  class H2PCacheEntry extends Bundle {
    val valid      = Bool()
    val tag        = UInt(tagSz.W)
    val slot       = UInt(slotSz.W)
    val resident   = Bool()
    val gen        = UInt(genBits.W)
    val h2h_ctr    = SInt(6.W)
    val misp_score = UInt(8.W)
    val bias       = SInt(weightBits.W)
    // Optional per-branch adaptive history-source tournament counters (v2 lightweight: 20 FFs/entry, 0 extra SRAM)
    val sel_gl     = if (h2pAdaptiveSel) Some(SInt(6.W)) else None
    val sel_gp     = if (h2pAdaptiveSel) Some(SInt(6.W)) else None
    val sel_l      = if (h2pAdaptiveSel) Some(SInt(6.W)) else None
    val sel_mode   = if (h2pAdaptiveSel) Some(UInt(2.W)) else None // 0=All, 1=G+L, 2=G+P, 3=L
  }

  class WeightWord extends Bundle {
    val gen = UInt(genBits.W)
    val w   = SInt(weightBits.W)
  }

  class H2PMeta extends Bundle {
    val hit        = Bool()
    val hit_idx    = UInt(h2pIdxSz.W)
    val hit_slot   = UInt(slotSz.W)
    val gen        = UInt(genBits.W)
    val pred       = Bool()
    val base_pred  = Bool()
    val resident   = Bool() // true iff this dynamic instance actually overrode TAGE at F3
    val train      = Bool()
    val lhist      = if (h2pUseLocal) Some(UInt(h2pLocalLength.W)) else None
    val adap_preds = if (h2pAdaptiveSel) Some(UInt(4.W)) else None // bit0=All, bit1=G+L, bit2=G+P, bit3=L
    val adap_mode  = if (h2pAdaptiveSel) Some(UInt(2.W)) else None
  }

  class SlhqEntry extends Bundle {
    val valid   = Bool()
    val ftq_idx = UInt(log2Ceil(ftqSz).W)
    val h2p_idx = UInt(h2pIdxSz.W)
    val gen     = UInt(genBits.W)
    val slot    = UInt(slotSz.W)
    val taken   = Bool()
  }

  val f3_meta_wire = Wire(new H2PMeta)
  override val metaSz = f3_meta_wire.asUInt.getWidth

  //-------------------------------------------------------------
  // Storage: Commit-side HIT + Frontend H2P Cache + Optional LHT/SLHQ + Weight Tables
  //-------------------------------------------------------------
  val hitTable = RegInit(VecInit(Seq.fill(hitNSets)(VecInit(Seq.fill(hitNWays)(0.U.asTypeOf(new HitEntry))))))
  val cache    = RegInit(VecInit(Seq.fill(entriesPerBank)(0.U.asTypeOf(new H2PCacheEntry))))

  val commitLhist = if (h2pUseLocal) {
    Some(RegInit(VecInit(Seq.fill(entriesPerBank)(0.U(h2pLocalLength.W)))))
  } else None

  val slhq = if (h2pLocalSpeculative) {
    Some(RegInit(VecInit(Seq.fill(h2pSlhqEntries)(0.U.asTypeOf(new SlhqEntry)))))
  } else None
  val slhqHead = if (h2pLocalSpeculative) Some(RegInit(0.U(log2Ceil(h2pSlhqEntries).W))) else None
  val slhqTail = if (h2pLocalSpeculative) Some(RegInit(0.U(log2Ceil(h2pSlhqEntries).W))) else None

  // Synchronous reset sweep for weight tables
  val doing_reset = RegInit(usePerceptron.B && (nTables > 0).B)
  val reset_idx   = RegInit(0.U(addrBits.W))
  when (doing_reset) {
    reset_idx := reset_idx + 1.U
    when (reset_idx === (totalRows - 1).U) { doing_reset := false.B }
  }

  // Non-blocking 32-cycle background scrubber when a cache entry reaches max generation (15).
  // gen = 0 is reserved exclusively for cleared/invalid rows, so stale weights can never be
  // resurrected after generation wraparound.
  val clear_active = RegInit(false.B)
  val clear_entry  = RegInit(0.U(h2pIdxSz.W))
  val clear_row    = RegInit(0.U(rowIdxBits.W))

  val weightTables = Seq.fill(nTables)(SyncReadMem(totalRows, UInt((genBits + weightBits).W)))
  val mems = (0 until nTables).map(t => (f"h2p_wtable$t", totalRows, genBits + weightBits))

  // Helper: compute chunk row indices for all enabled feature tables (strictly rowIdxBits wide)
  def computeTableHashes(ghist: UInt, lhist: UInt, phr: UInt): Seq[UInt] = {
    val rowMask = (1 << rowIdxBits) - 1
    def makeHash(bits: UInt, len: Int, salt: Int): UInt = {
      val base = foldBits(bits, len, rowIdxBits)
      val h = Wire(UInt(rowIdxBits.W))
      h := base ^ (salt & rowMask).U(rowIdxBits.W)
      require(h.getWidth == rowIdxBits)
      h
    }
    val gHashes = globalLens.zipWithIndex.map { case (len, idx) => makeHash(ghist, len, idx << 1) }
    val lHashes = localLens.zipWithIndex.map  { case (len, idx) => makeHash(lhist, len, idx + 1) }
    val pHashes = pathLens.zipWithIndex.map   { case (len, idx) => makeHash(phr,   len, idx + 2) }
    gHashes ++ lHashes ++ pHashes
  }

  //-------------------------------------------------------------
  // F1: Lookup H2P Cache + Build Speculative Local History + Issue Weight SRAM Reads
  //-------------------------------------------------------------
  val s1_req_tag = s1_idx(tagSz - 1, 0)
  val s1_hit_oh = VecInit((0 until entriesPerBank).map { e =>
    cache(e).valid && !(clear_active && (clear_entry === e.U)) &&
      (cache(e).tag === s1_req_tag) && s1_mask(cache(e).slot)
  })
  val s1_res_hit_oh = VecInit((0 until entriesPerBank).map { e =>
    s1_hit_oh(e) && cache(e).resident
  })
  val s1_hit      = !doing_reset && s1_valid && s1_hit_oh.asUInt.orR
  val s1_hit_idx  = Mux(s1_res_hit_oh.asUInt.orR, PriorityEncoder(s1_res_hit_oh), PriorityEncoder(s1_hit_oh))
  val s1_hit_ent  = cache(s1_hit_idx)
  val s1_hit_slot = s1_hit_ent.slot

  // Pre-compute SLHQ same-cycle enqueue acceptance (also reused below in SLHQ maintenance)
  val slhqEnqAccept = WireInit(false.B)

  val s1_slhq_hit = WireInit(false.B)
  val s1_lhist = if (h2pUseLocal) {
    val base = commitLhist.get(s1_hit_idx)
    if (h2pLocalSpeculative) {
      val q = slhq.get
      val h = slhqHead.get
      val enq = io.h2p_slhq_enq.get
      var cur = base
      var anyHit = false.B
      for (off <- 0 until h2pSlhqEntries) {
        val idx = (h + off.U)(log2Ceil(h2pSlhqEntries) - 1, 0)
        val matched = q(idx).valid && (q(idx).h2p_idx === s1_hit_idx) && (q(idx).gen === s1_hit_ent.gen)
        cur = Mux(matched, Cat(cur(h2pLocalLength - 2, 0), q(idx).taken), cur)
        anyHit = anyHit || matched
      }
      // 0-cycle bypass for an H2P instance enqueueing into SLHQ on this same cycle
      val enqMatched = slhqEnqAccept &&
        (enq.bits.info.h2p_idx === s1_hit_idx) &&
        (enq.bits.info.gen === s1_hit_ent.gen)
      cur = Mux(enqMatched, Cat(cur(h2pLocalLength - 2, 0), enq.bits.info.taken), cur)
      anyHit = anyHit || enqMatched

      s1_slhq_hit := s1_hit && anyHit
      cur
    } else {
      base
    }
  } else {
    0.U(1.W)
  }

  val s1_phr = io.f1_phr.getOrElse(0.U(1.W))
  val s1_hashes = computeTableHashes(io.f1_ghist, s1_lhist, s1_phr)
  val s2_raw_weights = weightTables.zip(s1_hashes).map { case (mem, hash) =>
    val addr = makeAddr(s1_hit_idx, hash)
    mem.read(addr, s1_hit).asTypeOf(new WeightWord)
  }

  //-------------------------------------------------------------
  // F2: Receive Weight SRAM Outputs + Shallow Signed Adder Tree
  //-------------------------------------------------------------
  val s2_hit      = RegNext(s1_hit, false.B)
  val s2_hit_idx  = RegNext(s1_hit_idx)
  val s2_hit_slot = RegNext(s1_hit_slot)
  val s2_resident = RegNext(s1_hit_ent.resident, false.B)
  val s2_gen      = RegNext(s1_hit_ent.gen)
  val s2_bias     = RegNext(s1_hit_ent.bias)
  val s2_lhist    = if (h2pUseLocal) Some(RegNext(s1_lhist)) else None
  val s2_sel_mode = if (h2pAdaptiveSel) Some(RegNext(s1_hit_ent.sel_mode.get, 0.U(2.W))) else None

  val nG = globalLens.size
  val nL = localLens.size
  val nP = pathLens.size

  val sumWidth = weightBits + 5 // 11-bit signed sum safely holds up to 13 x [-32, 31]
  val s2_w_vals = s2_raw_weights.map { ww =>
    Mux(ww.gen === s2_gen, ww.w, 0.S(weightBits.W)).pad(sumWidth)
  }

  val s2_adap_preds = if (h2pAdaptiveSel) Some(Wire(UInt(4.W))) else None
  val (s2_sum, s2_theta) = if (usePerceptron && nTables > 0) {
    if (h2pAdaptiveSel) {
      val s2_sumG = s2_w_vals.slice(0, nG).reduce(_ + _)
      val s2_sumL = s2_w_vals.slice(nG, nG + nL).reduce(_ + _)
      val s2_sumP = s2_w_vals.slice(nG + nL, nG + nL + nP).reduce(_ + _)
      val s2_bPad = s2_bias.pad(sumWidth)

      val s2_sumAll = s2_bPad + s2_sumG + s2_sumL + s2_sumP
      val s2_sumGL  = s2_bPad + s2_sumG + s2_sumL
      val s2_sumGP  = s2_bPad + s2_sumG + s2_sumP
      val s2_sumL0  = s2_bPad + s2_sumL

      s2_adap_preds.get := Cat(s2_sumL0 >= 0.S, s2_sumGP >= 0.S, s2_sumGL >= 0.S, s2_sumAll >= 0.S)
      val m = s2_sel_mode.get
      val selSum = MuxLookup(m, s2_sumAll)(Seq(
        1.U -> s2_sumGL,
        2.U -> s2_sumGP,
        3.U -> s2_sumL0
      ))
      val selTheta = MuxLookup(m, (2 * nTables + 6).S(sumWidth.W))(Seq(
        1.U -> (2 * (nG + nL) + 6).S(sumWidth.W),
        2.U -> (2 * (nG + nP) + 6).S(sumWidth.W),
        3.U -> (2 * nL + 6).S(sumWidth.W)
      ))
      (selSum, selTheta)
    } else {
      val total = (Seq(s2_bias.pad(sumWidth)) ++ s2_w_vals).reduce(_ + _)
      (total, trainTheta)
    }
  } else {
    s2_adap_preds.foreach(_ := 0.U)
    (0.S(sumWidth.W), trainTheta)
  }

  val s2_pred      = s2_sum >= 0.S
  val s2_abs       = Mux(s2_sum < 0.S, -s2_sum, s2_sum)
  val s2_train     = s2_abs < s2_theta
  val s2_confident = if (h2pConfGate) (s2_abs >= h2pConfThresh.S) else true.B
  val s2_override  = s2_resident && s2_confident

  //-------------------------------------------------------------
  // F3: Override TAGE/Loop Output When Resident (& Confident) + Emit Metadata & SLHQ Info
  //-------------------------------------------------------------
  val s3_hit        = RegNext(s2_hit, false.B)
  val s3_hit_idx    = RegNext(s2_hit_idx)
  val s3_hit_slot   = RegNext(s2_hit_slot)
  val s3_override   = RegNext(s2_override, false.B)
  val s3_gen        = RegNext(s2_gen)
  val s3_pred       = RegNext(s2_pred, false.B)
  val s3_train      = RegNext(s2_train, false.B)
  val s3_lhist      = s2_lhist.map(RegNext(_))
  val s3_adap_preds = s2_adap_preds.map(RegNext(_, 0.U(4.W)))
  val s3_adap_mode  = s2_sel_mode.map(RegNext(_, 0.U(2.W)))

  val s3_base_pred = io.resp_in(0).f3(s3_hit_slot).taken

  io.resp := io.resp_in(0)
  for (w <- 0 until bankWidth) {
    when (usePerceptron.B && s3_hit && s3_override && (s3_hit_slot === w.U)) {
      io.resp.f3(w).taken := s3_pred
    }
  }

  f3_meta_wire.hit       := s3_hit
  f3_meta_wire.hit_idx   := s3_hit_idx
  f3_meta_wire.hit_slot  := s3_hit_slot
  f3_meta_wire.gen       := s3_gen
  f3_meta_wire.pred      := s3_pred
  f3_meta_wire.base_pred := s3_base_pred
  f3_meta_wire.resident  := s3_override
  f3_meta_wire.train     := s3_train
  f3_meta_wire.lhist.foreach(_ := s3_lhist.get)
  f3_meta_wire.adap_preds.foreach(_ := s3_adap_preds.get)
  f3_meta_wire.adap_mode.foreach(_ := s3_adap_mode.get)
  io.f3_meta := f3_meta_wire.asUInt

  io.h2p_f3_slhq.foreach { out =>
    out.valid   := s3_hit
    out.h2p_idx := s3_hit_idx
    out.gen     := s3_gen
    out.slot    := s3_hit_slot
    out.taken   := io.resp.f3(s3_hit_slot).taken
  }

  //-------------------------------------------------------------
  // Commit Stage 0 (s0_update): Read Old Weights for RMW + Atomic SLHQ Pop & Commit LHT Update
  //-------------------------------------------------------------
  val s0_u_commit = s0_update.valid && s0_update.bits.is_commit_update
  val s0_u_meta   = s0_update.bits.meta.asTypeOf(new H2PMeta)
  val s0_u_tag    = s0_update_idx(tagSz - 1, 0)
  val s0_u_lhist  = s0_u_meta.lhist.getOrElse(0.U(1.W))
  val s0_u_phr    = s0_update.bits.phr.getOrElse(0.U(1.W))
  val s0_u_hashes = computeTableHashes(s0_update.bits.ghist, s0_u_lhist, s0_u_phr)
  val s0_u_addrs  = s0_u_hashes.map(h => makeAddr(s0_u_meta.hit_idx, h))

  val s1_rmw_raw = weightTables.zip(s0_u_addrs).map { case (mem, addr) =>
    mem.read(addr, usePerceptron.B && s0_u_commit && s0_u_meta.hit).asTypeOf(new WeightWord)
  }

  // Commit-time local history update & SLHQ maintenance (atomic handoff at s0_update!)
  val perf_slhq_squash = WireInit(false.B)
  val slhqInUse = VecInit((0 until entriesPerBank).map { e =>
    val inQueue = slhq.map { q =>
      VecInit((0 until h2pSlhqEntries).map(j => q(j).valid && (q(j).h2p_idx === e.U))).asUInt.orR
    }.getOrElse(false.B)
    val inEnq = io.h2p_slhq_enq.map { enq =>
      enq.valid && enq.bits.info.valid && (enq.bits.info.h2p_idx === e.U)
    }.getOrElse(false.B)
    val inPipe = if (h2pLocalSpeculative) {
      (s2_hit && (s2_hit_idx === e.U)) || (s3_hit && (s3_hit_idx === e.U))
    } else false.B
    inQueue || inEnq || inPipe
  })

  if (h2pUseLocal) {
    val lht = commitLhist.get
    // Update commitLhist at s0_update for EVERY committed BR slot matching an H2P cache entry.
    when (s0_u_commit) {
      for (e <- 0 until entriesPerBank) {
        when (cache(e).valid && (cache(e).tag === s0_u_tag) && s0_update.bits.br_mask(cache(e).slot)) {
          val taken = s0_update.bits.cfi_idx.valid &&
            (s0_update.bits.cfi_idx.bits === cache(e).slot) &&
            s0_update.bits.cfi_taken
          lht(e) := Cat(lht(e)(h2pLocalLength - 2, 0), taken)
        }
      }
    }
  }

  if (h2pLocalSpeculative) {
    val q     = slhq.get
    val head  = slhqHead.get
    val tail  = slhqTail.get
    val enq   = io.h2p_slhq_enq.get
    val redir = io.h2p_slhq_redir.get

    def ftqDist(base: UInt, x: UInt): UInt = {
      val w = log2Ceil(ftqSz) + 1
      val diff = Wire(UInt(w.W))
      diff := Mux(x >= base, x - base, x + ftqSz.U - base)
      diff
    }

    // 1) Atomic pop at s0_update when FTQ commits the packet matching slhq(head)
    val doPop = s0_u_commit && q(head).valid && (q(head).ftq_idx === s0_update.bits.ftq_idx.get)
    val headAfterPop = Mux(doPop, WrapInc(head, h2pSlhqEntries), head)

    when (redir.flush_all) {
      for (j <- 0 until h2pSlhqEntries) { q(j).valid := false.B }
      head := 0.U
      tail := 0.U
      perf_slhq_squash := VecInit((0 until h2pSlhqEntries).map(j => q(j).valid)).asUInt.orR
    }.elsewhen (redir.redirect_valid) {
      val redirDist = ftqDist(redir.bpd_ptr_d1, redir.redirect_ftq_idx)
      val cfiInThisBank = if (nBanks == 1) true.B else {
        (redir.cfi.cfi_idx < bankWidth.U) === (redir.cfi.start_bank === bankId.U)
      }
      val cfiInEarlierBank = if (nBanks == 1) false.B else {
        (redir.cfi.start_bank =/= bankId.U) && (redir.cfi.cfi_idx < bankWidth.U)
      }
      val mispSlot = redir.cfi.cfi_idx(slotSz - 1, 0)

      val keptVec = Wire(Vec(h2pSlhqEntries, Bool()))
      val squashedVec = Wire(Vec(h2pSlhqEntries, Bool()))
      for (j <- 0 until h2pSlhqEntries) {
        val poppedHere = doPop && (head === j.U)
        val live = q(j).valid && !poppedHere
        val dist = ftqDist(redir.bpd_ptr_d1, q(j).ftq_idx)
        val strictlyOlder = dist < redirDist
        val samePacket    = dist === redirDist

        val keepSame = WireInit(false.B)
        val updateTakenSame = WireInit(false.B)
        when (samePacket && redir.cfi.mispredict) {
          when (cfiInEarlierBank) {
            keepSame := !redir.cfi.taken
          }.elsewhen (cfiInThisBank) {
            when (q(j).slot === mispSlot) {
              keepSame := true.B
              updateTakenSame := true.B
            }.elsewhen (q(j).slot < mispSlot) {
              keepSame := true.B
            }.otherwise {
              keepSame := !redir.cfi.taken
            }
          }.otherwise {
            // Mispredict is in a later bank; this bank already executed before it.
            keepSame := true.B
          }
        }

        val keep = live && (strictlyOlder || keepSame)
        keptVec(j)     := keep
        squashedVec(j) := live && !keep
        when (!keep) {
          q(j).valid := false.B
        }.elsewhen (updateTakenSame) {
          q(j).taken := redir.cfi.taken
        }
      }
      head := headAfterPop
      tail := (headAfterPop + PopCount(keptVec.asUInt))(log2Ceil(h2pSlhqEntries) - 1, 0)
      perf_slhq_squash := squashedVec.asUInt.orR
    }.otherwise {
      when (doPop) {
        q(head).valid := false.B
        head := headAfterPop
      }
      val qFull = q(tail).valid && !(doPop && (head === tail))
      val enqEnt = cache(enq.bits.info.h2p_idx)
      val enqIdentityOk = enqEnt.valid && (enqEnt.gen === enq.bits.info.gen) &&
        !(clear_active && (clear_entry === enq.bits.info.h2p_idx))
      val doEnq = enq.valid && enq.bits.info.valid && !qFull && enqIdentityOk
      slhqEnqAccept := doEnq
      when (doEnq) {
        q(tail).valid   := true.B
        q(tail).ftq_idx := enq.bits.ftq_idx
        q(tail).h2p_idx := enq.bits.info.h2p_idx
        q(tail).gen     := enq.bits.info.gen
        q(tail).slot    := enq.bits.info.slot
        q(tail).taken   := enq.bits.info.taken
        tail := WrapInc(tail, h2pSlhqEntries)
      }
    }
  }

  //-------------------------------------------------------------
  // Commit Stage 1 (s1_update): Train Perceptron + Update Trial/Resident + HIT + TAGE Suppression
  //-------------------------------------------------------------
  val s1_u_commit = s1_update.valid && s1_update.bits.is_commit_update
  val s1_u_meta   = s1_update.bits.meta.asTypeOf(new H2PMeta)
  val s1_u_tag    = s1_update_idx(tagSz - 1, 0)
  val s1_u_addrs  = s0_u_addrs.map(RegNext(_))

  // 1-entry write-bypass per weight table for back-to-back commit to the same row.
  val wb_valid = RegInit(VecInit(Seq.fill(nTables max 1)(false.B)))
  val wb_addrs = Reg(Vec(nTables max 1, UInt(addrBits.W)))
  val wb_words = Reg(Vec(nTables max 1, new WeightWord))

  val s1_u_ent = cache(s1_u_meta.hit_idx)
  val s1_u_pred_matched = s1_u_commit && s1_u_meta.hit &&
    s1_u_ent.valid && (s1_u_ent.gen === s1_u_meta.gen) &&
    (s1_u_ent.tag === s1_u_tag) &&
    (s1_u_ent.slot === s1_u_meta.hit_slot) &&
    s1_update.bits.br_mask(s1_u_meta.hit_slot)

  val s1_u_actual_taken = s1_update.bits.cfi_idx.valid &&
    (s1_update.bits.cfi_idx.bits === s1_u_meta.hit_slot) &&
    s1_update.bits.cfi_taken

  val s1_u_perc_correct = s1_u_meta.pred === s1_u_actual_taken
  val s1_u_base_correct = s1_u_meta.base_pred === s1_u_actual_taken
  val s1_u_do_train     = usePerceptron.B && !doing_reset && s1_u_pred_matched &&
    (!s1_u_perc_correct || s1_u_meta.train)

  // Per-table write enables: when adaptive history selection is active, only active-mode sources
  // train on active_train (preventing over-training of L when All disagrees), while inactive
  // sources gently update only when All itself mispredicts so All can still recover on phase shifts.
  val s1_u_train_tables = (0 until nTables).map { t =>
    if (!h2pAdaptiveSel) {
      s1_u_do_train
    } else {
      val s1_u_mode     = s1_u_meta.adap_mode.get
      val s1_u_all_miss = usePerceptron.B && !doing_reset && s1_u_pred_matched &&
        (s1_u_meta.adap_preds.get(0) =/= s1_u_actual_taken)
      val usesThisSource = if (t < nG) {
        s1_u_mode =/= 3.U
      } else if (t < nG + nL) {
        s1_u_mode =/= 2.U
      } else {
        (s1_u_mode === 0.U) || (s1_u_mode === 2.U)
      }
      Mux(usesThisSource, s1_u_do_train, s1_u_all_miss)
    }
  }
  val s1_u_any_train = if (nTables > 0) VecInit(s1_u_train_tables).asUInt.orR else false.B

  val do_scrub_step = usePerceptron.B && (nTables > 0).B && !doing_reset && clear_active && !s1_u_any_train
  val scrub_addr    = makeAddr(clear_entry, clear_row)
  when (do_scrub_step) {
    when (clear_row === (rowsPerEntry - 1).U) {
      clear_active := false.B
      clear_row    := 0.U
    }.otherwise {
      clear_row    := clear_row + 1.U
    }
  }

  // Write weight tables (reset sweep, generation-wraparound scrub, or commit perceptron update)
  for (t <- 0 until nTables) {
    val doTrainT  = s1_u_train_tables(t)
    val bypassHit = wb_valid(t) && (wb_addrs(t) === s1_u_addrs(t))
    val curWord   = Mux(bypassHit, wb_words(t), s1_rmw_raw(t))
    val curW      = Mux(curWord.gen === s1_u_ent.gen, curWord.w, 0.S(weightBits.W))
    val nextWord  = Wire(new WeightWord)
    nextWord.gen := s1_u_ent.gen
    nextWord.w   := satWeight(curW, s1_u_actual_taken)

    // Single unified write port (1W2R instead of 3W2R) for clean FPGA BRAM/LUTRAM inference.
    val doWriteT = doing_reset || doTrainT || do_scrub_step
    val wAddrT   = Mux(doing_reset, reset_idx, Mux(doTrainT, s1_u_addrs(t), scrub_addr))
    val wDataT   = Mux(doing_reset || do_scrub_step, 0.U((genBits + weightBits).W), nextWord.asUInt)

    wb_valid(t) := doTrainT
    when (doWriteT) {
      weightTables(t).write(wAddrT, wDataT)
    }
    when (!doing_reset && doTrainT) {
      wb_addrs(t) := s1_u_addrs(t)
      wb_words(t) := nextWord
    }
  }

  // Performance event wires
  val perf_promote_hit_to_cache = WireInit(false.B)
  val perf_promote_resident     = WireInit(false.B)
  val perf_demote_resident      = WireInit(false.B)

  // Periodic decay for HIT misp_cnt, H2P cache misp_score, and adaptive selector counters every 2048 BR packets
  val decayCtr = RegInit(0.U(11.W))
  val s1_has_br = s1_u_commit && s1_update.bits.br_mask.orR
  val doDecay   = s1_has_br && (decayCtr === 2047.U)
  when (s1_has_br) { decayCtr := decayCtr + 1.U }

  when (doDecay) {
    for (s <- 0 until hitNSets; w <- 0 until hitNWays) {
      hitTable(s)(w).misp_cnt := hitTable(s)(w).misp_cnt >> 1
    }
    for (e <- 0 until entriesPerBank) {
      cache(e).misp_score := cache(e).misp_score >> 1
      if (h2pAdaptiveSel) {
        val dGL = decaySInt6(cache(e).sel_gl.get)
        val dGP = decaySInt6(cache(e).sel_gp.get)
        val dL  = decaySInt6(cache(e).sel_l.get)
        cache(e).sel_gl.get := dGL
        cache(e).sel_gp.get := dGP
        cache(e).sel_l.get  := dL
        val best12Score = Mux(dGL >= dGP, dGL, dGP)
        val best12Mode  = Mux(dGL >= dGP, 1.U(2.W), 2.U(2.W))
        val bestScore   = Mux(dL > best12Score, dL, best12Score)
        val bestMode    = Mux(dL > best12Score, 3.U(2.W), best12Mode)
        cache(e).sel_mode.get := Mux(bestScore >= h2pAdaptiveThresh.S, bestMode, 0.U(2.W))
      }
    }
  }

  // Update bias, head-to-head trial counter, adaptive history selector, and promotion/demotion on matched commit
  when (s1_u_pred_matched && usePerceptron.B) {
    when (s1_u_do_train) {
      cache(s1_u_meta.hit_idx).bias := satWeight(s1_u_ent.bias, s1_u_actual_taken)
    }
    // Under ConfGate, a Resident entry that fell back to TAGE due to low confidence
    // (s1_u_ent.resident && !s1_u_meta.resident) did NOT override TAGE, so do not penalize
    // h2h_ctr or pin misp_score for an unused prediction.
    val h2hActive = !h2pConfGate.B || !s1_u_ent.resident || s1_u_meta.resident
    val delta = Mux(!h2hActive, 0.S(6.W),
                Mux(s1_u_perc_correct && !s1_u_base_correct, 2.S(6.W),
                Mux(!s1_u_perc_correct && s1_u_base_correct, (-2).S(6.W), 0.S(6.W))))
    val nextH2H = satH2H(s1_u_ent.h2h_ctr, delta)
    cache(s1_u_meta.hit_idx).h2h_ctr := nextH2H

    if (h2pAdaptiveSel) {
      val ap = s1_u_meta.adap_preds.get
      val cAll = ap(0) === s1_u_actual_taken
      val cGL  = ap(1) === s1_u_actual_taken
      val cGP  = ap(2) === s1_u_actual_taken
      val cL   = ap(3) === s1_u_actual_taken
      def dSel(cSub: Bool): SInt = Mux(cSub && !cAll, 1.S(6.W), Mux(!cSub && cAll, (-1).S(6.W), 0.S(6.W)))
      val bGL = Mux(doDecay, decaySInt6(s1_u_ent.sel_gl.get), s1_u_ent.sel_gl.get)
      val bGP = Mux(doDecay, decaySInt6(s1_u_ent.sel_gp.get), s1_u_ent.sel_gp.get)
      val bL  = Mux(doDecay, decaySInt6(s1_u_ent.sel_l.get),  s1_u_ent.sel_l.get)
      val nGL = satH2H(bGL, dSel(cGL))
      val nGP = satH2H(bGP, dSel(cGP))
      val nL  = satH2H(bL,  dSel(cL))
      cache(s1_u_meta.hit_idx).sel_gl.get := nGL
      cache(s1_u_meta.hit_idx).sel_gp.get := nGP
      cache(s1_u_meta.hit_idx).sel_l.get  := nL
      val best12Score = Mux(nGL >= nGP, nGL, nGP)
      val best12Mode  = Mux(nGL >= nGP, 1.U(2.W), 2.U(2.W))
      val bestScore   = Mux(nL > best12Score, nL, best12Score)
      val bestMode    = Mux(nL > best12Score, 3.U(2.W), best12Mode)
      cache(s1_u_meta.hit_idx).sel_mode.get := Mux(bestScore >= h2pAdaptiveThresh.S, bestMode, 0.U(2.W))
    }

    // Keep useful resident entries hot when the perceptron saves TAGE mispredictions.
    when (h2hActive && s1_u_perc_correct && !s1_u_base_correct) {
      val baseScore = Mux(doDecay, s1_u_ent.misp_score >> 1, s1_u_ent.misp_score)
      cache(s1_u_meta.hit_idx).misp_score := Mux(baseScore >= 251.U, 255.U, baseScore + 4.U)
    }.elsewhen (s1_u_ent.resident && (!h2pConfGate.B || s1_u_meta.resident)) {
      val baseScore = Mux(doDecay, s1_u_ent.misp_score >> 1, s1_u_ent.misp_score)
      cache(s1_u_meta.hit_idx).misp_score := Mux(baseScore < 16.U, 16.U, baseScore)
    }

    when (!s1_u_ent.resident && (nextH2H >= h2pResPromoteThresh.S)) {
      cache(s1_u_meta.hit_idx).resident := true.B
      perf_promote_resident := true.B
    }.elsewhen (s1_u_ent.resident && (nextH2H <= (-4).S)) {
      cache(s1_u_meta.hit_idx).resident := false.B
      perf_demote_resident := true.B
    }
  }

  // Commit-side HIT monitor & H2P Cache allocation on BR misprediction
  val s1_is_misp_br = s1_u_commit && s1_update.bits.cfi_idx.valid &&
    s1_update.bits.cfi_is_br && s1_update.bits.cfi_mispredicted
  val s1_misp_slot  = s1_update.bits.cfi_idx.bits

  val s1_cache_misp_oh = VecInit((0 until entriesPerBank).map { e =>
    cache(e).valid && (cache(e).tag === s1_u_tag) && (cache(e).slot === s1_misp_slot)
  })
  val s1_cache_misp_hit = s1_cache_misp_oh.asUInt.orR
  val s1_cache_misp_idx = PriorityEncoder(s1_cache_misp_oh)

  val hitKey    = Cat(s1_u_tag, s1_misp_slot)
  val hitSetIdx = hitKey(log2Ceil(hitNSets) - 1, 0)
  val hitTag    = hitKey(log2Ceil(hitNSets) + hitTagSz - 1, log2Ceil(hitNSets))

  when (s1_is_misp_br) {
    when (s1_cache_misp_hit) {
      val curScore = Mux(doDecay, cache(s1_cache_misp_idx).misp_score >> 1, cache(s1_cache_misp_idx).misp_score)
      cache(s1_cache_misp_idx).misp_score := Mux(curScore >= 251.U, 255.U, curScore + 4.U)
    }.otherwise {
      // Lookup/update 2-way HIT
      val setEntries = hitTable(hitSetIdx)
      val hitWay0 = setEntries(0).valid && (setEntries(0).tag === hitTag)
      val hitWay1 = setEntries(1).valid && (setEntries(1).tag === hitTag)
      val hitAny  = hitWay0 || hitWay1
      val hitWay  = Mux(hitWay0, 0.U, 1.U)

      when (hitAny) {
        val curCnt = Mux(doDecay, setEntries(hitWay).misp_cnt >> 1, setEntries(hitWay).misp_cnt)
        val nextCnt = Mux(curCnt === 15.U, 15.U, curCnt + 1.U)
        hitTable(hitSetIdx)(hitWay).misp_cnt := nextCnt

        // Promote from HIT into H2P Cache once misp_cnt reaches threshold
        when (nextCnt >= h2pHitPromoteThresh.U) {
          val maxGen = ((1 << genBits) - 1).U(genBits.W)
          val entryBusy = VecInit((0 until entriesPerBank).map { e =>
            val scrubbing = clear_active && (clear_entry === e.U)
            val blockedWrap = usePerceptron.B && (nTables > 0).B && clear_active && (cache(e).gen === maxGen)
            slhqInUse(e) || scrubbing || blockedWrap
          })
          val emptyOh  = VecInit((0 until entriesPerBank).map(e => !cache(e).valid && !entryBusy(e)))
          val nonResOh = VecInit((0 until entriesPerBank).map(e => cache(e).valid && !cache(e).resident && !entryBusy(e)))
          val freeOh   = VecInit((0 until entriesPerBank).map(e => !entryBusy(e)))

          val victimPair = (0 until entriesPerBank).map { e =>
            // Prefer non-busy, empty, non-resident, lower misp_score
            val prio = Cat(entryBusy(e), cache(e).valid, cache(e).resident, cache(e).misp_score)
            (prio, e.U(h2pIdxSz.W))
          }.reduce { (a, b) =>
            val aSmaller = a._1 <= b._1
            (Mux(aSmaller, a._1, b._1), Mux(aSmaller, a._2, b._2))
          }
          val victimIdx = victimPair._2
          val canAlloc  = emptyOh.asUInt.orR || nonResOh.asUInt.orR ||
            (freeOh.asUInt.orR && (cache(victimIdx).misp_score < 8.U))

          when (canAlloc) {
            val needScrub = usePerceptron.B && (nTables > 0).B && (cache(victimIdx).gen === maxGen)
            when (needScrub) {
              // Scrub all 32 SRAM rows of victimIdx to gen=0, w=0 before reusing gen=1.
              // Keep HIT entry intact so the next misprediction allocates cleanly into victimIdx.
              cache(victimIdx).valid      := false.B
              cache(victimIdx).resident   := false.B
              cache(victimIdx).gen        := 0.U
              cache(victimIdx).h2h_ctr    := 0.S
              cache(victimIdx).misp_score := 0.U
              cache(victimIdx).bias       := 0.S
              cache(victimIdx).sel_gl.foreach(_ := 0.S)
              cache(victimIdx).sel_gp.foreach(_ := 0.S)
              cache(victimIdx).sel_l.foreach(_ := 0.S)
              cache(victimIdx).sel_mode.foreach(_ := 0.U)
              commitLhist.foreach(lht => lht(victimIdx) := 0.U)
              clear_active                := true.B
              clear_entry                 := victimIdx
              clear_row                   := 0.U
            }.otherwise {
              val nextGen = Mux(cache(victimIdx).gen === maxGen, 1.U(genBits.W), cache(victimIdx).gen + 1.U)
              cache(victimIdx).valid      := true.B
              cache(victimIdx).tag        := s1_u_tag
              cache(victimIdx).slot       := s1_misp_slot
              cache(victimIdx).resident   := h2pSuppressOnly.B
              cache(victimIdx).gen        := nextGen
              cache(victimIdx).h2h_ctr    := 0.S
              cache(victimIdx).misp_score := 8.U
              cache(victimIdx).bias       := 0.S
              cache(victimIdx).sel_gl.foreach(_ := 0.S)
              cache(victimIdx).sel_gp.foreach(_ := 0.S)
              cache(victimIdx).sel_l.foreach(_ := 0.S)
              cache(victimIdx).sel_mode.foreach(_ := 0.U)
              commitLhist.foreach(lht => lht(victimIdx) := 0.U)
              hitTable(hitSetIdx)(hitWay).valid    := false.B
              hitTable(hitSetIdx)(hitWay).misp_cnt := 0.U
              perf_promote_hit_to_cache := true.B
            }
          }
        }
      }.otherwise {
        val victimWay = Mux(!setEntries(0).valid, 0.U,
                        Mux(!setEntries(1).valid, 1.U,
                        Mux(setEntries(0).misp_cnt <= setEntries(1).misp_cnt, 0.U, 1.U)))
        hitTable(hitSetIdx)(victimWay).valid    := true.B
        hitTable(hitSetIdx)(victimWay).tag      := hitTag
        hitTable(hitSetIdx)(victimWay).misp_cnt := 1.U
      }
    }
  }

  //-------------------------------------------------------------
  // TAGE Update Suppression Signal (aligned to s1_update!)
  //-------------------------------------------------------------
  // When perceptron is enabled, suppress TAGE ONLY for the exact slot served as Resident during
  // this dynamic prediction (s1_u_meta.hit && s1_u_meta.resident), so a second Resident branch
  // in the same bank that was not served by the perceptron still updates TAGE normally.
  // In suppressOnly ablation mode (no perceptron override), suppress all Resident cache entries.
  val s1_cache_res_slot_mask = VecInit((0 until bankWidth).map { w =>
    VecInit((0 until entriesPerBank).map { e =>
      cache(e).valid && cache(e).resident && (cache(e).tag === s1_u_tag) && (cache(e).slot === w.U)
    }).asUInt.orR
  }).asUInt

  val s1_served_res_mask = if (usePerceptron) {
    Mux(s1_u_commit && s1_u_meta.hit && s1_u_meta.resident && s1_update.bits.br_mask(s1_u_meta.hit_slot),
      UIntToOH(s1_u_meta.hit_slot, bankWidth),
      0.U(bankWidth.W))
  } else {
    Mux(s1_u_commit, s1_cache_res_slot_mask & s1_update.bits.br_mask, 0.U(bankWidth.W))
  }

  io.suppress_tage_out := Mux(h2pSuppressTage.B && s1_u_commit, s1_served_res_mask, 0.U(bankWidth.W))

  //-------------------------------------------------------------
  // Diagnostic Counters (E36-E47)
  //-------------------------------------------------------------
  val s1_com_hit_br = VecInit((0 until entriesPerBank).map { e =>
    s1_u_commit && cache(e).valid && (cache(e).tag === s1_u_tag) && s1_update.bits.br_mask(cache(e).slot)
  }).asUInt
  val s1_misp_res = s1_is_misp_br && s1_served_res_mask(s1_misp_slot)
  val s1_suppress_br_cnt = PopCount(io.suppress_tage_out & s1_update.bits.br_mask)
  val s1_suppress_alloc  = s1_is_misp_br && io.suppress_tage_out(s1_misp_slot)

  io.perf.h2p_cnts(0)  := PopCount(s1_com_hit_br)
  io.perf.h2p_cnts(1)  := PopCount(s1_served_res_mask)
  io.perf.h2p_cnts(2)  := s1_misp_res.asUInt
  io.perf.h2p_cnts(3)  := (usePerceptron.B && s1_u_pred_matched && s1_u_perc_correct && !s1_u_base_correct).asUInt
  io.perf.h2p_cnts(4)  := (usePerceptron.B && s1_u_pred_matched && !s1_u_perc_correct && s1_u_base_correct).asUInt
  io.perf.h2p_cnts(5)  := s1_suppress_br_cnt
  io.perf.h2p_cnts(6)  := s1_suppress_alloc.asUInt
  io.perf.h2p_cnts(7)  := perf_promote_hit_to_cache.asUInt
  io.perf.h2p_cnts(8)  := perf_promote_resident.asUInt
  io.perf.h2p_cnts(9)  := perf_demote_resident.asUInt
  io.perf.h2p_cnts(10) := s1_slhq_hit.asUInt
  io.perf.h2p_cnts(11) := perf_slhq_squash.asUInt
}
