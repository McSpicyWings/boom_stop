package boom.ifu

import chisel3._
import chisel3.util._

import freechips.rocketchip.config.{Field, Parameters}
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.tilelink._

import boom.common._
import boom.util.{BoomCoreStringPrefix}


class ComposedBranchPredictorBank(bankId: Int = 0)(implicit p: Parameters) extends BranchPredictorBank()(p)
{

  val (baseComponents, baseResp) = getBPDComponents(io.resp_in(0), p)
  val h2pOpt = if (enableH2PPredictor) {
    val h2p = Module(new H2PBranchPredictorBank(bankId)(p))
    h2p.io := DontCare
    h2p.io.resp_in(0) := baseResp
    Some(h2p)
  } else None
  val components = baseComponents ++ h2pOpt.toSeq
  val resp = h2pOpt.map(_.io.resp).getOrElse(baseResp)
  io.resp := resp

  // Track each slot independently through the aligned predictor stages.
  // F1 hit is the initial provider (including a not-taken hit); later stages
  // receive credit only when the effective redirect decision changes.
  def redirects(p: BranchPrediction): Bool =
    p.predicted_pc.valid && (p.is_jal || (p.is_br && p.taken))
  for (w <- 0 until bankWidth) {
    val p1 = resp.f1(w)
    val p2 = resp.f2(w)
    val p3 = resp.f3(w)
    val src1 = Mux(p1.predicted_pc.valid && (p1.is_br || p1.is_jal),
      CommitPredictionSource.f1, CommitPredictionSource.sequential)
    val prev1Taken = RegNext(redirects(p1), false.B)
    val prev1Target = RegNext(p1.predicted_pc.bits)
    val src2 = Mux(CommitPredictionSource.changed(prev1Taken, prev1Target,
      redirects(p2), p2.predicted_pc.bits), CommitPredictionSource.f2,
      RegNext(src1, CommitPredictionSource.sequential))
    val prev2Taken = RegNext(redirects(p2), false.B)
    val prev2Target = RegNext(p2.predicted_pc.bits)
    val src3 = Mux(CommitPredictionSource.changed(prev2Taken, prev2Target,
      redirects(p3), p3.predicted_pc.bits), CommitPredictionSource.f3,
      RegNext(src2, CommitPredictionSource.sequential))
    io.resp.f1(w).pred_src := src1
    io.resp.f2(w).pred_src := src2
    io.resp.f3(w).pred_src := src3
  }


  var metas = 0.U(1.W)
  var meta_sz = 0
  for (c <- components) {
    c.io.f0_valid  := io.f0_valid
    c.io.f0_pc     := io.f0_pc
    c.io.f0_mask   := io.f0_mask
    c.io.f1_ghist  := io.f1_ghist
    c.io.f1_lhist  := io.f1_lhist
    c.io.f1_phr.foreach(_ := io.f1_phr.get)
    c.io.f3_fire   := io.f3_fire
    c.io.suppress_tage_update := (c match {
      case _: TageBranchPredictorBank => h2pOpt.map(_.io.suppress_tage_out).getOrElse(0.U)
      case _ => 0.U
    })
    c.io.h2p_slhq_enq.foreach(_ := io.h2p_slhq_enq.get)
    c.io.h2p_slhq_redir.foreach(_ := io.h2p_slhq_redir.get)
    if (c.metaSz > 0) {
      metas = (metas << c.metaSz) | c.io.f3_meta(c.metaSz-1,0)
    }
    meta_sz = meta_sz + c.metaSz
  }
  require(meta_sz < bpdMaxMetaLength)
  io.f3_meta := metas
  io.h2p_f3_slhq.foreach { out =>
    out := h2pOpt.map(_.io.h2p_f3_slhq.get).getOrElse(0.U.asTypeOf(out))
  }

  //PerfCounterSupport: aggregate perf from all sub-predictor components
  io.perf.tage_any_hit       := components.map(_.io.perf.tage_any_hit).reduce(_|_)
  io.perf.tage_provider_t0   := components.map(_.io.perf.tage_provider_t0).reduce(_|_)
  io.perf.tage_provider_t1   := components.map(_.io.perf.tage_provider_t1).reduce(_|_)
  io.perf.tage_provider_t2   := components.map(_.io.perf.tage_provider_t2).reduce(_|_)
  io.perf.tage_provider_t3   := components.map(_.io.perf.tage_provider_t3).reduce(_|_)
  io.perf.tage_provider_t4   := components.map(_.io.perf.tage_provider_t4).reduce(_|_)
  io.perf.tage_provider_t5   := components.map(_.io.perf.tage_provider_t5).reduce(_|_)
  io.perf.tage_alloc_attempt := components.map(_.io.perf.tage_alloc_attempt).reduce(_||_)
  io.perf.tage_alloc_success := components.map(_.io.perf.tage_alloc_success).reduce(_||_)
  io.perf.tage_alloc_fail    := components.map(_.io.perf.tage_alloc_fail).reduce(_||_)
  io.perf.tage_alloc_t0      := components.map(_.io.perf.tage_alloc_t0).reduce(_||_)
  io.perf.tage_alloc_t1      := components.map(_.io.perf.tage_alloc_t1).reduce(_||_)
  io.perf.tage_alloc_t2      := components.map(_.io.perf.tage_alloc_t2).reduce(_||_)
  io.perf.tage_alloc_t3      := components.map(_.io.perf.tage_alloc_t3).reduce(_||_)
  io.perf.tage_alloc_t4      := components.map(_.io.perf.tage_alloc_t4).reduce(_||_)
  io.perf.tage_alloc_t5      := components.map(_.io.perf.tage_alloc_t5).reduce(_||_)
  io.perf.tage_alloc_fail_no_provider := components.map(_.io.perf.tage_alloc_fail_no_provider).reduce(_||_)
  io.perf.tage_alloc_fail_provider_t0 := components.map(_.io.perf.tage_alloc_fail_provider_t0).reduce(_||_)
  io.perf.tage_alloc_fail_provider_t1 := components.map(_.io.perf.tage_alloc_fail_provider_t1).reduce(_||_)
  io.perf.tage_alloc_fail_provider_t2 := components.map(_.io.perf.tage_alloc_fail_provider_t2).reduce(_||_)
  io.perf.tage_alloc_fail_provider_t3 := components.map(_.io.perf.tage_alloc_fail_provider_t3).reduce(_||_)
  io.perf.tage_alloc_fail_provider_t4 := components.map(_.io.perf.tage_alloc_fail_provider_t4).reduce(_||_)
  io.perf.loop_override_cnt  := components.map(_.io.perf.loop_override_cnt).reduce(_|_)
  io.perf.loop_override_misp := components.map(_.io.perf.loop_override_misp).reduce(_||_)
  io.perf.loop_pcnt_modified := components.map(_.io.perf.loop_pcnt_modified).reduce(_||_)
  io.perf.loop_conf_degraded := components.map(_.io.perf.loop_conf_degraded).reduce(_||_)
  for (k <- 0 until 12) {
    io.perf.h2p_cnts(k) := components.map(_.io.perf.h2p_cnts(k)).reduce(_ + _)
  }

  var update_meta = io.update.bits.meta
  for (c <- components.reverse) {
    c.io.update := io.update
    c.io.update.bits.meta := update_meta
    update_meta = update_meta >> c.metaSz
  }

  val mems = components.map(_.mems).flatten

}
