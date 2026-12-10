include "Roots.dfy"

module Triangles {
  import opened Rationals
  import opened Roots

  function {:isolate_assertions} Hypotenuse(a: Rational, b: Rational): (r: Rational)
    ensures r == Sqrt(HypotenuseRadicand(a, b))
    ensures r.num >= 0
  {
    Sqrt(HypotenuseRadicand(a, b))
  }

  opaque function HypotenuseRadicand(a: Rational, b: Rational): (r: Rational)
    ensures r.Value() == a.Value() * a.Value() + b.Value() * b.Value()
    ensures r.num >= 0
  {
    var sum := Add(Mul(a, a), Mul(b, b));
    NonnegativeValue(a);
    NonnegativeValue(b);
    SumOfSquares(a.Value(), b.Value());
    NonnegativeValue(sum);
    sum
  }

  function MissingLeg(diagonal: Rational, leg: Rational): (r: Rational)
    requires leg.num >= 0 && leg.Value() < diagonal.Value()
    ensures r == Sqrt(LegRadicand(diagonal, leg))
    ensures r.num >= 0
  {
    Sqrt(LegRadicand(diagonal, leg))
  }

  /** Pythagorean difference of squares, factored to keep the radicand positive. */
  opaque function {:isolate_assertions} LegRadicand(diagonal: Rational, leg: Rational): (a: Rational)
    requires leg.num >= 0 && leg.Value() < diagonal.Value()
    ensures a.Value() == (diagonal.Value() + leg.Value()) * (diagonal.Value() - leg.Value())
    ensures a.num > 0
  {
    NonnegativeValue(leg);
    var sum := Add(diagonal, leg);
    var delta := Sub(diagonal, leg);
    PositiveProduct(sum.Value(), delta.Value());
    var difference := Mul(sum, delta);
    NonnegativeValue(difference);
    difference
  }

  lemma SumOfSquares(a: real, b: real)
    ensures 0.0 <= a * a + b * b
    ensures a != 0.0 || b != 0.0 ==> 0.0 < a * a + b * b
  {
    assert a * a >= 0.0 && b * b >= 0.0;
    if a != 0.0 { assert a * a > 0.0; }
    if b != 0.0 { assert b * b > 0.0; }
  }

  lemma PositiveProduct(a: real, b: real)
    requires a > 0.0 && b > 0.0
    ensures a * b > 0.0
  {
    if a * b <= 0.0 { assert (a * b) / b <= 0.0; }
  }

  lemma NonnegativeValue(a: Rational)
    ensures a.num >= 0 <==> a.Value() >= 0.0
    ensures a.num == 0 <==> a.Value() == 0.0
  {
    SignOfRatio(a.num, a.den);
    assert a.Value() * (a.den as real) == a.num as real;
  }
}
