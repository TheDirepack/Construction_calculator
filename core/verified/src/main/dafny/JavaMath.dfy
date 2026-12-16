include "Rationals.dfy"

/** Contracts for the numerical primitives supplied by the JVM. */
module JavaMath {
  import opened Rationals

  function {:axiom} {:extern "com.thedirepack.constructioncalc.verified.jvm.JavaMath", "sqrt"} SqrtApprox(a: Rational): (r: Rational)
    requires a.num >= 0
    ensures r.num >= 0
    ensures a.num == 0 ==> r.num == 0
}
