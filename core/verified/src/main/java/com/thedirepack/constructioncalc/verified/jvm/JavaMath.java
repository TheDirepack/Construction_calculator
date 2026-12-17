package com.thedirepack.constructioncalc.verified.jvm;

import com.thedirepack.constructioncalc.verified.Rationals.Fraction;
import com.thedirepack.constructioncalc.verified.Rationals.__default;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;

/** The JVM boundary for numerical primitives used by Dafny. */
public final class JavaMath {
    private JavaMath() {}

    public static Fraction sqrt(Fraction value) {
        BigInteger numerator = value.dtor_num();
        BigInteger denominator = value.dtor_den();
        if (numerator.signum() < 0 || denominator.signum() <= 0) {
            throw new IllegalArgumentException("Square root expects a nonnegative rational with a positive denominator");
        }
        if (numerator.signum() == 0) {
            return value;
        }

        // Shift by an even exponent to put the radicand in [1/2, 4).
        int exponent = Math.floorDiv(numerator.bitLength() - denominator.bitLength(), 2);
        if (exponent > 0) {
            denominator = denominator.shiftLeft(2 * exponent);
        } else {
            numerator = numerator.shiftLeft(-2 * exponent);
        }

        double scaled = new BigDecimal(numerator)
            .divide(new BigDecimal(denominator), MathContext.DECIMAL128)
            .doubleValue();
        BigDecimal root = BigDecimal.valueOf(StrictMath.sqrt(scaled));
        BigInteger rootNumerator = root.unscaledValue();
        BigInteger rootDenominator = BigInteger.TEN.pow(root.scale());
        if (exponent > 0) {
            rootNumerator = rootNumerator.shiftLeft(exponent);
        } else {
            rootDenominator = rootDenominator.shiftLeft(-exponent);
        }
        return __default.Of(rootNumerator, rootDenominator);
    }
}
