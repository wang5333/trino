/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.sql.ir.optimizer.rule;

import com.google.common.collect.ImmutableMap;
import io.trino.Session;
import io.trino.sql.PlannerContext;
import io.trino.sql.ir.Bind;
import io.trino.sql.ir.Call;
import io.trino.sql.ir.Expression;
import io.trino.sql.ir.Lambda;
import io.trino.sql.ir.optimizer.IrOptimizerRule;
import io.trino.sql.planner.Symbol;
import io.trino.sql.planner.SymbolAllocator;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.trino.metadata.GlobalFunctionCatalog.builtinFunctionName;
import static io.trino.operator.scalar.TryFunction.TRY_FUNCTION_NAME;
import static io.trino.sql.ir.IrExpressions.mayFail;
import static io.trino.sql.planner.ExpressionSymbolInliner.inlineSymbols;

/// Remove a `$try` wrapper when its body can never fail. E.g,
///
/// - `$try(() -> a + b) -> a + b`  (when the body is infallible)
///
/// `TRY(e)` desugars to `$try(() -> e)`, which catches a [io.trino.spi.TrinoException] raised while
/// evaluating `e` and returns `NULL` instead.
public class RemoveRedundantTry
        implements IrOptimizerRule
{
    private final PlannerContext context;

    public RemoveRedundantTry(PlannerContext context)
    {
        this.context = context;
    }

    @Override
    public Optional<Expression> apply(Expression expression, Session session, SymbolAllocator symbolAllocator, Map<Symbol, Expression> bindings)
    {
        if (!(expression instanceof Call call) || !call.function().name().equals(builtinFunctionName(TRY_FUNCTION_NAME))) {
            return Optional.empty();
        }

        Optional<Expression> body = tryBody(call.arguments().getFirst());
        if (body.isEmpty() || mayFail(context, body.get())) {
            return Optional.empty();
        }

        return body;
    }

    /// The expression evaluated inside the `$try`, recovered from its `function(T)` argument. That argument is
    /// a zero-argument [Lambda], or — once lambda-capture desugaring has run — a [Bind] supplying the captured
    /// values, in which case the captured parameters are inlined back to reconstruct the original expression.
    private static Optional<Expression> tryBody(Expression argument)
    {
        return switch (argument) {
            case Lambda lambda -> Optional.of(lambda.body());
            case Bind bind -> {
                List<Symbol> parameters = bind.function().arguments();
                List<Expression> values = bind.values();
                ImmutableMap.Builder<Symbol, Expression> captures = ImmutableMap.builderWithExpectedSize(values.size());
                for (int i = 0; i < values.size(); i++) {
                    captures.put(parameters.get(i), values.get(i));
                }
                Map<Symbol, Expression> captured = captures.buildOrThrow();
                yield Optional.of(inlineSymbols(symbol -> captured.getOrDefault(symbol, symbol.toSymbolReference()), bind.function().body()));
            }
            default -> Optional.empty();
        };
    }
}
