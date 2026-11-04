package p2pgate.monero.verifier;

import java.util.ArrayList;
import java.util.List;

import scala.Tuple2;

/**
 * Minimal sigma-state interop shims for the poster's offline transaction
 * assembly (the {@code $}-named Scala companions Kotlin cannot call directly).
 * The same bridge pattern as p2pgate's {@code ErgoBridge}/{@code SigmaBridge},
 * cut down to what the attestation rotation needs: boxes, candidates, tokens,
 * a Coll[Byte] register, an unsigned transaction without context variables
 * (oracle.es has no getVar), and the offline preheader.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class SigmaInterop {

    private SigmaInterop() {}

    public static <T> scala.collection.immutable.IndexedSeq<T> indexedSeq(List<T> items) {
        return org.ergoplatform.sdk.JavaHelpers$.MODULE$.toIndexedSeq(items);
    }

    public static sigma.Coll<Object> collFrom(byte[] bytes) {
        return org.ergoplatform.sdk.JavaHelpers$.MODULE$.collFrom(bytes);
    }

    public static sigma.Coll<Tuple2<sigma.Coll<Object>, Object>> tokens(List<Tuple2<byte[], Long>> toks) {
        List<Tuple2<sigma.Coll<Object>, Object>> items = new ArrayList<>();
        for (Tuple2<byte[], Long> t : toks) {
            items.add(Tuple2.apply(collFrom(t._1()), (Object) t._2()));
        }
        sigma.data.RType<?> rtype = sigma.data.RType$.MODULE$.pairRType(
                org.ergoplatform.sdk.JavaHelpers$.MODULE$.TokenIdRType(),
                org.ergoplatform.sdk.JavaHelpers$.MODULE$.JLongRType());
        sigma.CollBuilder b = collFrom(new byte[0]).builder();
        return b.fromItems(indexedSeq(items), (sigma.data.RType<Tuple2<sigma.Coll<Object>, Object>>) rtype);
    }

    public static sigma.Coll<Tuple2<sigma.Coll<Object>, Object>> emptyTokens() {
        return org.ergoplatform.ErgoBox$.MODULE$.$lessinit$greater$default$3();
    }

    public static scala.collection.Map<org.ergoplatform.ErgoBox.NonMandatoryRegisterId, sigma.ast.EvaluatedValue<? extends sigma.ast.SType>> emptyRegs() {
        return org.ergoplatform.ErgoBox$.MODULE$.$lessinit$greater$default$4();
    }

    public static sigma.ast.EvaluatedValue<? extends sigma.ast.SType> bytesConst(byte[] b) {
        return sigma.ast.ByteArrayConstant.apply(b);
    }

    public static org.ergoplatform.ErgoBox.NonMandatoryRegisterId regId(int i) {
        return (org.ergoplatform.ErgoBox.NonMandatoryRegisterId) org.ergoplatform.ErgoBox$.MODULE$.registerByIndex(i);
    }

    /** Registers from (register index 4..9, Coll[Byte] value) pairs — the only shape the poster writes. */
    public static scala.collection.Map<org.ergoplatform.ErgoBox.NonMandatoryRegisterId, sigma.ast.EvaluatedValue<? extends sigma.ast.SType>> byteRegs(
            List<Tuple2<Integer, byte[]>> entries) {
        scala.collection.immutable.Map<org.ergoplatform.ErgoBox.NonMandatoryRegisterId, sigma.ast.EvaluatedValue<? extends sigma.ast.SType>> m =
                scala.collection.immutable.Map$.MODULE$.empty();
        for (Tuple2<Integer, byte[]> e : entries) {
            m = m.updated(regId(e._1()), bytesConst(e._2()));
        }
        return m;
    }

    public static org.ergoplatform.ErgoBox box(
            long value, sigma.ast.ErgoTree tree,
            sigma.Coll<Tuple2<sigma.Coll<Object>, Object>> tokens,
            scala.collection.Map<org.ergoplatform.ErgoBox.NonMandatoryRegisterId, sigma.ast.EvaluatedValue<? extends sigma.ast.SType>> regs,
            String txId, short index, int creationHeight) {
        return new org.ergoplatform.ErgoBox(value, tree, tokens, regs, txId, index, creationHeight);
    }

    public static org.ergoplatform.ErgoBoxCandidate candidate(
            long value, sigma.ast.ErgoTree tree, int creationHeight,
            sigma.Coll<Tuple2<sigma.Coll<Object>, Object>> tokens,
            scala.collection.Map<org.ergoplatform.ErgoBox.NonMandatoryRegisterId, sigma.ast.EvaluatedValue<? extends sigma.ast.SType>> regs) {
        return new org.ergoplatform.ErgoBoxCandidate(value, tree, creationHeight, tokens, regs);
    }

    /** An unsigned transaction with no context extensions (oracle.es reads no context vars). */
    public static org.ergoplatform.UnsignedErgoLikeTransaction unsignedTx(
            List<org.ergoplatform.ErgoBox> inputs,
            List<org.ergoplatform.ErgoBoxCandidate> outputs) {
        List<org.ergoplatform.UnsignedInput> ins = new ArrayList<>();
        for (org.ergoplatform.ErgoBox b : inputs) {
            ins.add(org.ergoplatform.Input.apply(b.id(), sigma.interpreter.ProverResult$.MODULE$.empty()));
        }
        return org.ergoplatform.UnsignedErgoLikeTransaction.apply(
                indexedSeq(ins),
                (scala.collection.immutable.IndexedSeq<org.ergoplatform.DataInput>)
                        scala.collection.immutable.IndexedSeq$.MODULE$.empty(),
                indexedSeq(outputs));
    }

    public static sigma.interpreter.ContextExtension emptyExt() {
        return sigma.interpreter.ContextExtension$.MODULE$.empty();
    }

    /** Offline preheader: only the height is real (mirrors p2pgate's TxAssembly.offlinePreHeader). */
    public static sigma.PreHeader preHeader(int height, long timestampMs) {
        // The miner pk is never read by oracle.es; g^1 (the generator) stands in.
        sigma.crypto.Platform.Ecp generator =
                new sigmastate.crypto.DLogProtocol.DLogProverInput(java.math.BigInteger.ONE).publicImage().value();
        return sigmastate.eval.CPreHeader.apply(
                (byte) 1,
                collFrom(new byte[32]),
                timestampMs,
                0L,
                height,
                sigma.data.CGroupElement.apply(generator),
                collFrom(new byte[]{1, 1, 1}));
    }
}
