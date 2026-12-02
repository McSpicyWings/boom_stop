package boom.ifu

import chisel3._
import chisel3.util._

import freechips.rocketchip.config.{Field, Parameters}
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.tilelink._

import boom.common._
import boom.util.{BoomCoreStringPrefix, WrapInc}

import scala.math.min

case class BoomFAMicroBTBParams(
  nWays: Int = 16,
  offsetSz: Int = 13
)


class FAMicroBTBBranchPredictorBank(params: BoomFAMicroBTBParams = BoomFAMicroBTBParams())(implicit p: Parameters) extends BranchPredictorBank()(p)
{
  override val nWays         = params.nWays
  val tagSz         = vaddrBitsExtended - log2Ceil(fetchWidth) - 1
  val offsetSz      = params.offsetSz

  def bimWrite(v: UInt, taken: Bool): UInt = {
    val old_bim_sat_taken  = v === 3.U
    val old_bim_sat_ntaken = v === 0.U
    Mux(old_bim_sat_taken  &&  taken, 3.U,
      Mux(old_bim_sat_ntaken && !taken, 0.U,
      Mux(taken, v + 1.U, v - 1.U)))
  }

  require(isPow2(nWays))

  class MicroBTBEntry extends Bundle {
    val offset   = SInt(offsetSz.W)
  }

  class RawMicroBTBMeta extends Bundle {
    val is_br = Bool()
    val tag   = UInt(tagSz.W)
    val ctr   = UInt(2.W)
  }

  class MicroBTBMeta extends Bundle {
    val is_br = Bool()
    val tag   = UInt(tagSz.W)
    val ctr   = UInt(2.W)
    val entry_valid = Bool()
    val ctr_valid = Bool()
    val early_dir_valid = Bool()
    val early_taken = Bool()
  }

  def branchTaken(entry: MicroBTBMeta): Bool =
    Mux(entry.early_dir_valid, entry.early_taken, entry.ctr_valid && entry.ctr(1))

  class MicroBTBPredictMeta extends Bundle {
    val hits  = Vec(bankWidth, Bool())
    val write_way = UInt(log2Ceil(nWays).W)
  }

  class EarlySlot extends Bundle {
    val valid = Bool()
    val is_br = Bool()
    val offset = SInt(offsetSz.W)
    val dir_valid = Bool()
    val taken = Bool()
  }

  class EarlyGroup extends Bundle {
    val tag = UInt(tagSz.W)
    val slots = Vec(bankWidth, new EarlySlot)
    def validMask: UInt = VecInit(slots.map(_.valid)).asUInt
  }

  val s1_meta = Wire(new MicroBTBPredictMeta)
  override val metaSz = s1_meta.asUInt.getWidth

  val mems = Nil

  val s1_req_tag   = s1_idx

  val s1_resp   = Wire(Vec(bankWidth, Valid(UInt(vaddrBitsExtended.W))))
  val s1_taken  = Wire(Vec(bankWidth, Bool()))
  val s1_is_br  = Wire(Vec(bankWidth, Bool()))
  val s1_is_jal = Wire(Vec(bankWidth, Bool()))

  if (useRawFAuBTB) {
    val meta     = RegInit((0.U).asTypeOf(Vec(nWays, Vec(bankWidth, new RawMicroBTBMeta))))
    val btb      = Reg(Vec(nWays, Vec(bankWidth, new MicroBTBEntry)))

    val s1_hit_ohs = VecInit((0 until bankWidth) map { i =>
      VecInit((0 until nWays) map { w =>
        meta(w)(i).tag === s1_req_tag(tagSz-1,0)
      })
    })
    val s1_hits     = s1_hit_ohs.map { oh => oh.reduce(_||_) }
    val s1_hit_ways = s1_hit_ohs.map { oh => PriorityEncoder(oh) }

    for (w <- 0 until bankWidth) {
      val entry_meta = meta(s1_hit_ways(w))(w)
      s1_resp(w).valid := s1_valid && s1_hits(w)
      s1_resp(w).bits  := (s1_pc.asSInt + (w << 1).S + btb(s1_hit_ways(w))(w).offset).asUInt
      s1_is_br(w)      := s1_resp(w).valid &&  entry_meta.is_br
      s1_is_jal(w)     := s1_resp(w).valid && !entry_meta.is_br
      s1_taken(w)      := !entry_meta.is_br || entry_meta.ctr(1)

      s1_meta.hits(w)     := s1_hits(w)
    }
    val alloc_way = {
      val r_metas = Cat(VecInit(meta.map(e => VecInit(e.map(_.tag)))).asUInt, s1_idx(tagSz-1,0))
      val l = log2Ceil(nWays)
      val nChunks = (r_metas.getWidth + l - 1) / l
      val chunks = (0 until nChunks) map { i =>
        r_metas(min((i+1)*l, r_metas.getWidth)-1, i*l)
      }
      chunks.reduce(_^_)
    }
    s1_meta.write_way := Mux(s1_hits.reduce(_||_),
      PriorityEncoder(s1_hit_ohs.map(_.asUInt).reduce(_|_)),
      alloc_way)

    for (w <- 0 until bankWidth) {
      io.resp.f1(w).predicted_pc := s1_resp(w)
      io.resp.f1(w).is_br        := s1_is_br(w)
      io.resp.f1(w).is_jal       := s1_is_jal(w)
      io.resp.f1(w).taken        := s1_taken(w)

      io.resp.f2(w) := RegNext(io.resp.f1(w))
      io.resp.f3(w) := RegNext(io.resp.f2(w))
    }
    io.f3_meta := RegNext(RegNext(s1_meta.asUInt))

    val s1_update_cfi_idx = s1_update.bits.cfi_idx.bits
    val s1_update_meta    = s1_update.bits.meta.asTypeOf(new MicroBTBPredictMeta)
    val s1_update_write_way = s1_update_meta.write_way

    val new_offset_value = (s1_update.bits.target.asSInt -
      (s1_update.bits.pc + (s1_update.bits.cfi_idx.bits << 1)).asSInt)

    // Write the BTB with the target
    when (s1_update.valid && s1_update.bits.cfi_taken && s1_update.bits.cfi_idx.valid && s1_update.bits.is_commit_update) {
      btb(s1_update_write_way)(s1_update_cfi_idx).offset := new_offset_value
    }

    // Write the meta
    for (w <- 0 until bankWidth) {
      when (s1_update.valid && s1_update.bits.is_commit_update &&
        (s1_update.bits.br_mask(w) ||
          (s1_update_cfi_idx === w.U && s1_update.bits.cfi_taken && s1_update.bits.cfi_idx.valid))) {
        val was_taken = (s1_update_cfi_idx === w.U && s1_update.bits.cfi_idx.valid &&
          (s1_update.bits.cfi_taken || s1_update.bits.cfi_is_jal))

        meta(s1_update_write_way)(w).is_br := s1_update.bits.br_mask(w)
        meta(s1_update_write_way)(w).tag   := s1_update_idx
        meta(s1_update_write_way)(w).ctr   := Mux(!s1_update_meta.hits(w),
          Mux(was_taken, 3.U, 0.U),
          bimWrite(meta(s1_update_write_way)(w).ctr, was_taken)
        )
      }
    }
  } else {
  val meta     = RegInit((0.U).asTypeOf(Vec(nWays, Vec(bankWidth, new MicroBTBMeta))))
  val btb      = Reg(Vec(nWays, Vec(bankWidth, new MicroBTBEntry)))
  val useSideBuffer = faubtbEarlyBufferEntries > 0
  val sideRows = if (useSideBuffer) {
    Some(RegInit(0.U.asTypeOf(Vec(faubtbEarlyBufferEntries, new EarlyGroup))))
  } else None
  val sideVerified = if (useSideBuffer) {
    Some(RegInit(VecInit(Seq.fill(faubtbEarlyBufferEntries)(0.U(bankWidth.W)))))
  } else None

  val s1_hit_ohs = VecInit((0 until bankWidth) map { i =>
    VecInit((0 until nWays) map { w =>
      meta(w)(i).entry_valid && meta(w)(i).tag === s1_req_tag(tagSz-1,0)
    })
  })
  val s1_hits     = s1_hit_ohs.map { oh => oh.reduce(_||_) }
  val s1_hit_ways = s1_hit_ohs.map { oh => PriorityEncoder(oh) }

  val s1_side_used = Wire(Vec(bankWidth, Bool()))
  val s1_side = sideRows.map { rows =>
    val hit = VecInit(rows.map(row => row.validMask.orR && row.tag === s1_req_tag(tagSz - 1, 0)))
    (hit.asUInt.orR, Mux1H(hit, rows))
  }

  for (w <- 0 until bankWidth) {
    val entry_meta = meta(s1_hit_ways(w))(w)
    val mainValid = s1_valid && s1_hits(w)
    val mainOffset = btb(s1_hit_ways(w))(w).offset
    val offset = WireDefault(mainOffset)
    val isBr = WireDefault(entry_meta.is_br)
    s1_side_used(w) := false.B
    s1_taken(w) := !entry_meta.is_br || branchTaken(entry_meta)
    for ((hit, group) <- s1_side) {
      val slot = group.slots(w)
      s1_side_used(w) := s1_valid && s1_mask(w) && !mainValid && hit && slot.valid
      when (s1_side_used(w)) {
        offset := slot.offset
        isBr := slot.is_br
        s1_taken(w) := !slot.is_br || Mux(slot.dir_valid, slot.taken,
          s1_hits(w) && entry_meta.is_br && branchTaken(entry_meta))
      }
    }
    s1_resp(w).valid := mainValid || s1_side_used(w)
    s1_resp(w).bits  := (s1_pc.asSInt + (w << 1).S + offset).asUInt
    s1_is_br(w)      := s1_resp(w).valid && isBr
    s1_is_jal(w)     := s1_resp(w).valid && !isBr

    s1_meta.hits(w)     := s1_hits(w)
  }
  // Keep the packed FTQ metadata layout. Writes select a way from the current table.
  s1_meta.write_way := PriorityEncoder(s1_hit_ohs.map(_.asUInt).reduce(_|_))

  for (w <- 0 until bankWidth) {
    io.resp.f1(w).predicted_pc := s1_resp(w)
    io.resp.f1(w).is_br        := s1_is_br(w)
    io.resp.f1(w).is_jal       := s1_is_jal(w)
    io.resp.f1(w).taken        := s1_taken(w)

    io.resp.f2(w) := RegNext(io.resp.f1(w))
    io.resp.f3(w) := RegNext(io.resp.f2(w))
  }
  io.f3_meta := RegNext(RegNext(s1_meta.asUInt))

  val commit = s1_update.bits
  val actualTaken = Mux(commit.cfi_idx.valid && commit.cfi_taken,
    UIntToOH(commit.cfi_idx.bits, bankWidth), 0.U(bankWidth.W))
  val commitMask = commit.br_mask | actualTaken
  val doCommit = s1_update.valid && commit.is_commit_update && commitMask.orR

  val killEarly = io.faubtb_early_kill
  val f2Fill = io.faubtb_f2_update.map(_.valid).getOrElse(false.B)
  val f3Fill = enableFAuBTBEarlyF3.B && io.faubtb_early_update.valid && !f2Fill
  val earlyF0 = io.faubtb_f2_update.map(f2 => Mux(f2.valid, f2, io.faubtb_early_update))
    .getOrElse(io.faubtb_early_update)
  val earlyIsF3 = RegNext(f3Fill, false.B)
  val earlyS1 = RegNext(earlyF0.bits)
  val earlyS1Valid = RegNext((f2Fill || f3Fill) && !killEarly, false.B)

  val minOffset = (-(BigInt(1) << (offsetSz - 1))).S
  val maxOffset = ((BigInt(1) << (offsetSz - 1)) - 1).S
  def targetDelta(pc: UInt, target: UInt, slot: Int): SInt =
    // Slots past an RVC boundary still use the bank's slot PC as the base.
    target.zext - (pc + (slot << 1).U).zext
  def targetFits(target: UInt, delta: SInt): Bool =
    !target(0) && delta >= minOffset && delta <= maxOffset

  val incoming = Wire(new EarlyGroup)
  incoming.tag := fetchIdx(earlyS1.pc)(tagSz - 1, 0)
  for ((slot, i) <- incoming.slots.zipWithIndex) {
    val target = earlyS1.targets(i)
    val delta = targetDelta(earlyS1.pc, target, i)
    slot.valid := earlyS1.slot_mask(i) && targetFits(target, delta)
    slot.offset := delta
    slot.is_br := earlyS1.br_mask(i)
    slot.dir_valid := ((earlyIsF3 && enableFAuBTBEarlyBRDir.B) || (!earlyIsF3 && enableFAuBTBEarlyF2.B)) && slot.is_br
    slot.taken := slot.dir_valid && earlyS1.taken_mask(i)
  }

  val promotion = for (rows <- sideRows; verified <- sideVerified) yield {
    val ready = VecInit(verified.map(_.orR)).asUInt
    val way = PriorityEncoder(ready)
    val group = WireDefault(rows(way))
    for ((slot, i) <- group.slots.zipWithIndex) { slot.valid := verified(way)(i) }
    (ready.orR, group)
  }
  val doPromotion = !doCommit && !killEarly && promotion.map(_._1).getOrElse(false.B)
  val canWriteEarly = enableFAuBTBEarlyUpdate.B && !doCommit && !killEarly && (earlyS1Valid || doPromotion)
  val fill = promotion.map { case (_, group) => Mux(doPromotion, group, incoming) }.getOrElse(incoming)
  val commitTag = fetchIdx(commit.pc)(tagSz - 1, 0)
  val updateTag = Mux(doCommit, commitTag, fill.tag)

  val groupHits = VecInit(meta.map { way =>
    way.map(entry => entry.entry_valid && entry.tag === updateTag).reduce(_ || _)
  }).asUInt
  val emptyWays = VecInit(meta.map(way => !way.map(_.entry_valid).reduce(_ || _))).asUInt
  val hashedWay = if (nWays == 1) 0.U else {
    val tagsAndPC = Cat(VecInit(meta.map(way => VecInit(way.map(_.tag)))).asUInt, updateTag)
    val width = log2Ceil(nWays)
    (0 until tagsAndPC.getWidth by width).map { start =>
      tagsAndPC(min(start + width, tagsAndPC.getWidth) - 1, start)
    }.reduce(_ ^ _)
  }
  val newGroupWay = if (useSideBuffer) {
    val available = meta.map { way => VecInit(way.map(entry => !entry.entry_valid)).asUInt & fill.validMask }
    val allOpen = VecInit(available.map(_ === fill.validMask)).asUInt
    val anyOpen = VecInit(available.map(_.orR)).asUInt
    val candidates = Mux(allOpen.orR, allOpen, anyOpen)
    Mux(doCommit || doPromotion || !candidates.orR, hashedWay, PriorityEncoder(candidates))
  } else hashedWay
  val updateWay = Mux(groupHits.orR, PriorityEncoder(groupHits),
    Mux(emptyWays.orR, PriorityEncoder(emptyWays), newGroupWay))

  val mainFill = Wire(Vec(bankWidth, Bool()))
  val bufferFill = Wire(Vec(bankWidth, Bool()))
  for (slot <- 0 until bankWidth) {
    val entry = meta(updateWay)(slot)
    val data = btb(updateWay)(slot)
    val candidate = fill.slots(slot)
    val isBr = Mux(doCommit, commit.br_mask(slot), candidate.is_br)
    val sameTag = entry.entry_valid && entry.tag === updateTag
    val same = sameTag && entry.is_br === isBr
    val changed = !same || data.offset =/= candidate.offset ||
      (candidate.dir_valid && branchTaken(entry) =/= candidate.taken)
    val needsBuffer = useSideBuffer.B && !doPromotion && entry.entry_valid && !sameTag
    mainFill(slot) := canWriteEarly && candidate.valid && !needsBuffer
    bufferFill(slot) := canWriteEarly && candidate.valid && needsBuffer

    when (doCommit && commitMask(slot)) {
      when (actualTaken(slot)) {
        val delta = targetDelta(commit.pc, commit.target, slot)
        val fits = targetFits(commit.target, delta)
        when (fits) {
          entry.tag := updateTag
          entry.entry_valid := true.B
          entry.is_br := isBr
          data.offset := delta
          entry.ctr_valid := isBr
          entry.ctr := Mux(isBr,
            Mux(same && entry.ctr_valid, bimWrite(entry.ctr, true.B), 3.U),
            1.U)
          entry.early_dir_valid := false.B
        }.elsewhen (sameTag) {
          entry.entry_valid := false.B
          entry.ctr_valid := false.B
          entry.early_dir_valid := false.B
        }
      }.otherwise {
        entry.tag := updateTag
        entry.entry_valid := true.B
        entry.is_br := true.B
        entry.ctr_valid := true.B
        entry.ctr := Mux(same && entry.ctr_valid, bimWrite(entry.ctr, false.B), 0.U)
        entry.early_dir_valid := false.B
      }
    }.elsewhen (mainFill(slot) && changed) {
      entry.tag := updateTag
      entry.entry_valid := true.B
      entry.is_br := isBr
      data.offset := candidate.offset
      when (!same) {
        entry.ctr := 1.U
        entry.ctr_valid := false.B
      }
      when (candidate.dir_valid || !same) {
        entry.early_dir_valid := candidate.dir_valid
        entry.early_taken := candidate.taken
      }
    }
  }
  when (doCommit || mainFill.asUInt.orR) {
    assert(PopCount(groupHits) <= 1.U, "FAuBTB group matched multiple ways")
  }

  for (rows <- sideRows; verified <- sideVerified; (_, f1Group) <- s1_side) {
    val f2Used = RegNext(s1_side_used.asUInt, 0.U) & io.faubtb_demand_mask.get
    val f2Entry = RegEnable(f1Group, s1_side_used.asUInt.orR)
    val used = rows.map { row =>
      VecInit(row.slots.zip(f2Entry.slots).zipWithIndex.map { case ((slot, snapshot), i) =>
        !killEarly && f2Used(i) && row.tag === f2Entry.tag && slot.valid && slot.asUInt === snapshot.asUInt
      }).asUInt
    }

    val replace = RegInit(0.U(log2Ceil(faubtbEarlyBufferEntries).W))
    val hits = VecInit(rows.map(row => row.validMask.orR && row.tag === fill.tag)).asUInt
    val empty = VecInit(rows.map(row => !row.validMask.orR)).asUInt
    val protectedRows = VecInit(used.map(_.orR)).asUInt
    val victim = Mux(protectedRows(replace), PriorityEncoder(~protectedRows), replace)
    val insertWay = Mux(hits.orR, PriorityEncoder(hits), Mux(empty.orR, PriorityEncoder(empty), victim))
    val insert = bufferFill.asUInt.orR
    when (insert) {
      assert(PopCount(hits) <= 1.U, "FAuBTB buffer group matched multiple rows")
      when (!hits.orR) { replace := WrapInc(insertWay, faubtbEarlyBufferEntries) }
    }

    for ((row, ri) <- rows.zipWithIndex) {
      val incomingRow = insert && insertWay === ri.U
      val replaceRow = incomingRow && !hits(ri)
      val nextVerified = WireDefault(VecInit(verified(ri).asBools))
      when (replaceRow) { row.tag := fill.tag }
      for ((slot, i) <- row.slots.zipWithIndex) {
        val sameCommit = doCommit && row.tag === commitTag && commitMask(i)
        val repaired = s1_update.valid && row.tag === commitTag && commit.btb_mispredicts(i)
        val placed = row.tag === updateTag && mainFill(i)
        val newSlot = incomingRow && bufferFill(i) && !used(ri)(i)
        when (used(ri)(i)) { nextVerified(i) := true.B }
        when (sameCommit) { slot.dir_valid := false.B }
        when (placed || repaired || (sameCommit && (actualTaken(i) || !slot.is_br)) || replaceRow) {
          slot.valid := false.B
          nextVerified(i) := false.B
        }
        when (newSlot && (replaceRow || !slot.valid || slot.asUInt =/= fill.slots(i).asUInt)) {
          slot := fill.slots(i)
          nextVerified(i) := false.B
        }
        when (killEarly) {
          slot.dir_valid := false.B
          nextVerified(i) := false.B
        }
      }
      verified(ri) := nextVerified.asUInt
    }
  }

  when (killEarly) {
    for (way <- meta; entry <- way) { entry.early_dir_valid := false.B }
  }
  }

}

