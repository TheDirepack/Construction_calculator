include "Rationals.dfy"

/** Contracts for the numerical primitives supplied by the JVM. */
module JavaMath {
  import opened Rationals

  /**
   * Relative error bound for [SqrtApprox]. The JVM adapter divides in DECIMAL128 (34 digits),
   * converts the scaled radicand and its square root through binary64 (two roundings of at most
   * half an ulp each), and parses the shortest decimal form of that double. Those error sources
   * total well under 1e-15; 1e-12 leaves several orders of magnitude of margin.
   */
  function SqrtErrorBound(): real { 1.0 / 1000000000000.0 }

  /**
   * Square root of an exact nonnegative rational, returned as an exact rational approximation.
   * The enclosure is checked by squaring the nonnegative result against the exact radicand:
   * `(1 - bound)^2 * a <= r^2 <= (1 + bound)^2 * a`.
   */
  function {:axiom} {:extern "com.thedirepack.constructioncalc.verified.jvm.JavaMath", "sqrt"} SqrtApprox(a: Rational): (r: Rational)
    requires a.num >= 0
    ensures r.num >= 0
    ensures a.num == 0 ==> r.num == 0
    ensures a.num == 0 ==> r.Value() == 0.0
    ensures (1.0 - SqrtErrorBound()) * (1.0 - SqrtErrorBound()) * a.Value()
      <= r.Value() * r.Value()
    ensures r.Value() * r.Value()
      <= (1.0 + SqrtErrorBound()) * (1.0 + SqrtErrorBound()) * a.Value()
}
