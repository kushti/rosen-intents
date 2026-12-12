// Ported from ~/ergo/p2pgate/contracts/src/main/java/p2pgate/contracts/CompilerBridge.java @ f2b7aef (2026-10-13); package unchanged.
package p2pgate.contracts;

import scala.collection.immutable.Map;
import scala.collection.immutable.Map$;

/**
 * Java-side interop shims for sigma-state internals that Kotlin source cannot name
 * ({@code $}-suffixed Scala classes: companion objects and the {@code SSigmaProp$}
 * type parameter).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class CompilerBridge {

    private CompilerBridge() {}

    public static Map<String, Object> emptyEnv() {
        return (Map<String, Object>) (Map<?, ?>) Map$.MODULE$.<String, Object>empty();
    }

    /** Converts a successful compile result into a constant-segregated ErgoTree. */
    public static sigma.ast.ErgoTree toErgoTree(sigma.compiler.CompilerResult<?> result) {
        sigma.ast.Value<sigma.ast.SType> tree = result.buildTree();
        sigma.ast.Value<sigma.ast.SSigmaProp$> prop = (sigma.ast.Value<sigma.ast.SSigmaProp$>) (sigma.ast.Value<?>) tree;
        return sigma.ast.ErgoTree.fromProposition(prop);
    }

    public static sigma.ast.ErgoTree compileAsV6(
            sigma.compiler.SigmaCompiler compiler, Map<String, Object> env, String code) {
        return sigma.VersionContext.withVersions(
                (byte) 3, (byte) 3,
                (scala.Function0<sigma.ast.ErgoTree>) () -> {
                    sigma.compiler.CompilerResult<sigma.compiler.ir.IRContext> result =
                            compiler.compile(env, code, new sigma.compiler.ir.CompiletimeIRContext());
                    sigma.ast.Value<sigma.ast.SType> tree = result.buildTree();
                    sigma.ast.Value<sigma.ast.SSigmaProp$> prop =
                            (sigma.ast.Value<sigma.ast.SSigmaProp$>) (sigma.ast.Value<?>) tree;
                    return sigma.ast.ErgoTree$.MODULE$.fromProposition(
                            sigma.ast.ErgoTree$.MODULE$.headerWithVersion(
                                    sigma.ast.ErgoTree$.MODULE$.ZeroHeader(), (byte) 3),
                            prop);
                });
    }
}
