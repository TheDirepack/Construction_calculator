package com.thedirepack.constructioncalc.core.measure

import com.thedirepack.constructioncalc.core.math.Rational
import com.thedirepack.constructioncalc.verified.Expressions.Token as VerifiedToken
import com.thedirepack.constructioncalc.verified.Expressions.__default as Expressions
import com.thedirepack.constructioncalc.verified.Quantities.Error as VerifiedError
import com.thedirepack.constructioncalc.verified.Quantities.Measurement
import com.thedirepack.constructioncalc.verified.Quantities.Operation
import com.thedirepack.constructioncalc.verified.Quantities.Outcome
import com.thedirepack.constructioncalc.verified.Quantities.__default as Quantities
import com.thedirepack.constructioncalc.verified.Roots.__default as Roots
import dafny.DafnySequence
import java.math.BigInteger

enum class Operator(val symbol: String, internal val verified: Operation) {
    ADD("+", Operation.create_Plus()),
    SUBTRACT("−", Operation.create_Minus()),
    MULTIPLY("×", Operation.create_Times()),
    DIVIDE("÷", Operation.create_Over());

    val precedence: Int get() = Expressions.Precedence(verified).toInt()
}

/** One piece of an expression as built by the keypad. */
sealed interface Token {
    /** A measurement or number being typed, in [MeasureLiteral] syntax. */
    data class Literal(val text: String) : Token

    data class Op(val operator: Operator) : Token

    /**
     * An already-computed value, e.g. the previous answer or one recalled from history.
     * [preferInches] remembers whether it came from an inches-only calculation (null = unknown).
     * [fromPreviousAnswer] is true when it is the previous finished answer carried into the next
     * calculation (chaining with an operator, `x²`, `√`, or `Ans`), so a calculation tape can link the steps.
     */
    data class Value(
        val quantity: Quantity,
        val preferInches: Boolean? = null,
        val fromPreviousAnswer: Boolean = false,
    ) : Token

    /** Grouping open parenthesis `(`. */
    data object OpenParen : Token

    /** Grouping close parenthesis `)`. */
    data object CloseParen : Token

    /** Prefix unary square root `√`. */
    data object Sqrt : Token

    /** Postfix unary square `²`. */
    data object Square : Token
}

/**
 * Evaluates a token list with normal precedence (`²` and unary `−`/`√` before `×` `÷` before `+` `−`),
 * parentheses, and dimension tracking.
 *
 * Unit rules:
 * - Adding or subtracting a plain number and a length treats the number as inches (`5' + 6` = 5' 6").
 * - Multiplying adds dimensions (ft × ft = sq ft), dividing subtracts them (sq ft ÷ ft = ft).
 * - Squaring (`x²`) doubles the dimension power: NUMBER → NUMBER, LENGTH → AREA; AREA/VOLUME rejected.
 * - Square root (`√`) halves the dimension power: NUMBER → NUMBER, AREA → LENGTH; negative or odd dimension rejected.
 * - Results beyond volume, or below a plain number, are rejected.
 */
object Evaluator {

    fun evaluate(tokens: List<Token>): Quantity {
        val literalErrors = mutableMapOf<Int, Exception>()
        val input = tokens.mapIndexed { index, token ->
            when (token) {
                is Token.Literal -> {
                    val value = try {
                        Outcome.create_Success(MeasureLiteral.parse(token.text).toVerified())
                    } catch (error: Exception) {
                        literalErrors[index] = error
                        Outcome.create_Failure(VerifiedError.create_InvalidLiteral(BigInteger.valueOf(index.toLong())))
                    }
                    VerifiedToken.create_Operand(value)
                }
                is Token.Value -> VerifiedToken.create_Operand(Outcome.create_Success(token.quantity.toVerified()))
                is Token.Op -> VerifiedToken.create_Binary(token.operator.verified)
                Token.OpenParen -> VerifiedToken.create_Open()
                Token.CloseParen -> VerifiedToken.create_Close()
                Token.Sqrt -> VerifiedToken.create_Sqrt()
                Token.Square -> VerifiedToken.create_Squared()
            }
        }
        return Expressions.Evaluate(DafnySequence.fromList(VerifiedToken._typeDescriptor(), input))
            .toQuantity(literalErrors)
    }

    /**
     * Like [evaluate] but ignores trailing operators/prefixes and auto-closes unmatched `(`,
     * for a live preview while typing.
     */
    fun preview(tokens: List<Token>): Quantity? {
        val trimmed = tokens.dropLastWhile { it is Token.Op || it is Token.Sqrt }
        if (trimmed.isEmpty()) return null
        val balanced = closeOpenParens(trimmed)
        return try {
            evaluate(balanced)
        } catch (_: CalcException) {
            null
        }
    }

    /** Appends closing parentheses for any unmatched `(` in [tokens]. */
    internal fun closeOpenParens(tokens: List<Token>): List<Token> {
        var depth = 0
        for (t in tokens) {
            when (t) {
                Token.OpenParen -> depth++
                Token.CloseParen -> if (depth > 0) depth--
                else -> Unit
            }
        }
        return if (depth > 0) tokens + List(depth) { Token.CloseParen } else tokens
    }

    fun apply(op: Operator, a: Quantity, b: Quantity): Quantity =
        Quantities.Apply(op.verified, a.toVerified(), b.toVerified()).toQuantity()

    fun applySquare(q: Quantity): Quantity = Quantities.Square(q.toVerified()).toQuantity()

    fun applySqrt(q: Quantity): Quantity = Quantities.Root(q.toVerified()).toQuantity()

    /** Exact for rational squares, otherwise an approximation using the Java math library. */
    internal fun sqrtRational(value: Rational): Rational {
        require(value.signum >= 0)
        return Rational.fromVerified(Roots.Sqrt(value.fraction))
    }

    private fun Quantity.toVerified() = Measurement.create(value.fraction, BigInteger.valueOf(dimension.power.toLong()))

    private fun Outcome.toQuantity(literalErrors: Map<Int, Exception> = emptyMap()): Quantity {
        if (is_Success()) {
            val value = dtor_value()
            return Quantity(Rational.fromVerified(value.dtor_amount()), dimension(value.dtor_power()))
        }
        val error = dtor_error()
        throw when {
            error.is_InvalidLiteral() -> literalErrors.getValue(error.dtor_index().toInt())
            error.is_Incomplete() -> CalcException.Incomplete()
            error.is_DivideByZero() -> CalcException.DivideByZero()
            error.is_NegativeRoot() -> CalcException.Syntax("Can't take square root of a negative value")
            error.is_BeyondCubic() -> CalcException.UnitMismatch("Result is beyond cubic units")
            error.is_CannotCombine() -> CalcException.UnitMismatch(
                "Can't combine ${dimension(error.dtor_left()).label} and ${dimension(error.dtor_right()).label}",
            )
            error.is_CannotDivide() -> CalcException.UnitMismatch(
                "Can't divide ${dimension(error.dtor_left()).label} by ${dimension(error.dtor_right()).label}",
            )
            error.is_CannotSquare() -> CalcException.UnitMismatch("Can't square ${dimension(error.dtor_power()).label}")
            error.is_CannotRoot() -> CalcException.UnitMismatch("Can't take square root of ${dimension(error.dtor_power()).label}")
            else -> CalcException.Syntax()
        }
    }

    private fun dimension(power: BigInteger): Dimension = checkNotNull(Dimension.ofPower(power.toInt()))

    private val Dimension.label
        get() = when (this) {
            Dimension.NUMBER -> "a number"
            Dimension.LENGTH -> "length"
            Dimension.AREA -> "area"
            Dimension.VOLUME -> "volume"
        }
}

/** Renders tokens for display, e.g. `5' 3 1/2" + −2"` or `√(3'² + 4'²)`. */
object ExpressionText {
    fun format(tokens: List<Token>, precision: Precision, style: LengthStyle): String =
        format(tokens, LengthFormat.imperial(precision, style))

    /** Recalled values are shown in [format]'s system; typed literals as typed. */
    fun format(tokens: List<Token>, format: LengthFormat): String = buildString {
        tokens.forEachIndexed { i, token ->
            val previous = tokens.getOrNull(i - 1)
            val afterUnaryMinus = previous is Token.Op && previous.operator == Operator.SUBTRACT &&
                (i == 1 || tokens[i - 2] is Token.Op || tokens[i - 2] == Token.OpenParen || tokens[i - 2] == Token.Sqrt)
            val noSpaceBefore = i == 0 ||
                afterUnaryMinus ||
                previous == Token.OpenParen ||
                previous == Token.Sqrt ||
                token == Token.CloseParen ||
                token == Token.Square
            if (!noSpaceBefore) append(' ')
            when (token) {
                is Token.Literal -> append(MeasureLiteral.display(token.text))
                is Token.Value -> append(MeasureFormat.primary(token.quantity, format))
                is Token.Op -> append(token.operator.symbol)
                Token.OpenParen -> append('(')
                Token.CloseParen -> append(')')
                Token.Sqrt -> append('√')
                Token.Square -> append('²')
            }
        }
    }
}
