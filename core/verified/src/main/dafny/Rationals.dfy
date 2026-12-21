include "Integers.dfy"

/**
 * Exact fractions: the number type behind every measurement.
 * A fraction is always in lowest terms with a positive denominator, so equal values are equal data.
 */
module Rationals {
  import opened Integers

  datatype Fraction = Fraction(num: int, den: int) {
    predicate Valid() { den > 0 && Gcd(Abs(num), den) == 1 }

    /** The number this fraction stands for. Specifications only; never compiled. */
    ghost function Value(): real
      requires den > 0
    {
      num as real / den as real
    }
  }

  type Rational = f: Fraction | f.Valid() witness Fraction(0, 1)

  function Whole(n: int): (r: Rational)
    ensures r.num == n && r.den == 1
    ensures r.Value() == n as real
  {
    assert Abs(n) % 1 == 0;
    assert Gcd(Abs(n), 1) == 1;
    Fraction(n, 1)
  }

  /** n/d in lowest terms. */
  function Of(n: int, d: int): (r: Rational)
    requires d != 0
    ensures r.num * d == n * r.den
    ensures r.Value() == n as real / d as real
  {
    var g := Gcd(Abs(n), Abs(d));
    ReducedIsCoprime(Abs(n), Abs(d));
    var an := Abs(n) / g;
    var ad := Abs(d) / g;
    var negative := (n < 0) != (d < 0);
    var r := Fraction(if negative then -an else an, ad);
    assert ad > 0;
    assert r.num * d == n * r.den by {
      assert an * (ad * g) == (an * g) * ad;
      assert an * Abs(d) == Abs(n) * ad;
    }
    RatioEqual(r.num, r.den, n, d);
    r
  }

  lemma RatioEqual(a: int, b: int, c: int, d: int)
    requires b != 0 && d != 0
    ensures a * d == c * b <==> a as real / b as real == c as real / d as real
  {
    var x := a as real / b as real;
    var y := c as real / d as real;
    var br := b as real;
    var dr := d as real;
    assert x * br == a as real;
    assert y * dr == c as real;
    assert (a * d) as real == x * br * dr;
    assert (c * b) as real == y * dr * br;
    if a * d == c * b {
      assert (x - y) * (br * dr) == 0.0;
      assert br * dr != 0.0;
    }
  }

  /** Same value means same data, so structural equality is numeric equality. */
  lemma EqualValuesAreEqual(a: Rational, b: Rational)
    ensures a == b <==> a.Value() == b.Value()
  {
    RatioEqual(a.num, a.den, b.num, b.den);
    if a.Value() == b.Value() { LowestTermsUnique(a.num, a.den, b.num, b.den); }
  }

  function Add(a: Rational, b: Rational): (r: Rational)
    ensures r.Value() == a.Value() + b.Value()
  {
    SumOfRatios(a.num, a.den, b.num, b.den);
    Of(a.num * b.den + b.num * a.den, a.den * b.den)
  }

  function Neg(a: Rational): (r: Rational)
    ensures r.Value() == -a.Value()
  {
    NegatedRatio(a.num, a.den);
    Fraction(-a.num, a.den)
  }

  function Sub(a: Rational, b: Rational): (r: Rational)
    ensures r.Value() == a.Value() - b.Value()
  {
    Add(a, Neg(b))
  }

  function Mul(a: Rational, b: Rational): (r: Rational)
    ensures r.Value() == a.Value() * b.Value()
  {
    ProductOfRatios(a.num, a.den, b.num, b.den);
    Of(a.num * b.num, a.den * b.den)
  }

  function Div(a: Rational, b: Rational): (r: Rational)
    requires b.num != 0
    ensures b.Value() != 0.0
    ensures r.Value() == a.Value() / b.Value()
  {
    QuotientOfRatios(a.num, a.den, b.num, b.den);
    Of(a.num * b.den, a.den * b.num)
  }

  function AbsValue(a: Rational): (r: Rational)
    ensures r.Value() == if a.Value() < 0.0 then -a.Value() else a.Value()
  {
    SignOfRatio(a.num, a.den);
    if a.num < 0 then Neg(a) else a
  }

  /** -1, 0 or 1 as `a` is less than, equal to or greater than `b`. */
  function Compare(a: Rational, b: Rational): (c: int)
    ensures c == if a.Value() < b.Value() then -1 else if a.Value() > b.Value() then 1 else 0
  {
    OrderOfRatios(a.num, a.den, b.num, b.den);
    OrderOfRatios(b.num, b.den, a.num, a.den);
    Sign(a.num * b.den - b.num * a.den)
  }

  /** The nearest integer to n/d. At a tie, the interval includes the integer farther from zero. */
  ghost predicate IsNearest(n: int, d: int, k: int)
  {
    var error := 2 * (n - k * d);
    if n < 0 then -d < error <= d else -d <= error < d
  }

  function RoundRatio(n: int, d: int): (k: int)
    requires d > 0
    ensures IsNearest(n, d, k)
  {
    var m := (2 * Abs(n) + d) / (2 * d);
    RoundedMagnitude(Abs(n), d, m);
    if n < 0 then -m else m
  }

  /** Nearest whole number of 1/steps, halves away from zero: steps = 16 counts sixteenths. */
  function RoundToSteps(a: Rational, steps: int): (k: int)
    ensures IsNearest(a.num * steps, a.den, k)
  {
    RoundRatio(a.num * steps, a.den)
  }

  lemma NearestIsUnique(n: int, d: int, j: int, k: int)
    requires d > 0 && IsNearest(n, d, j) && IsNearest(n, d, k)
    ensures j == k
  {
    assert -2 * d < 2 * (j - k) * d < 2 * d by {
      assert 2 * (j - k) * d == 2 * (n - k * d) - 2 * (n - j * d);
    }
    if j > k { assert (2 * (j - k)) * d >= 2 * d; }
    if j < k { assert (2 * (j - k)) * d <= -2 * d; }
  }

  /** Largest whole number of 1/steps not above `a`. */
  function FloorToSteps(a: Rational, steps: int): (k: int)
    ensures k * a.den <= a.num * steps < (k + 1) * a.den
  {
    var s := a.num * steps;
    assert s == a.den * (s / a.den) + s % a.den;
    s / a.den
  }

  /** Smallest whole number of 1/steps not below `a`. */
  function CeilToSteps(a: Rational, steps: int): (k: int)
    ensures (k - 1) * a.den < a.num * steps <= k * a.den
  {
    var s := -(a.num * steps);
    assert s == a.den * (s / a.den) + s % a.den;
    -(s / a.den)
  }

  // Arithmetic facts about ratios, kept apart so each function above stays readable.

  lemma NegatedRatio(a: int, b: int)
    requires b > 0
    ensures (-a) as real / b as real == -(a as real / b as real)
  {
    var x := a as real / b as real;
    assert (-a) as real == (-x) * b as real;
    DivideOut(-x, b as real);
  }

  lemma SumOfRatios(a: int, b: int, c: int, d: int)
    requires b > 0 && d > 0
    ensures b * d > 0
    ensures (a * d + c * b) as real / (b * d) as real == a as real / b as real + c as real / d as real
  {
    var x := a as real / b as real;
    var y := c as real / d as real;
    var br, dr := b as real, d as real;
    assert (b * d) as real == br * dr;
    assert (a * d + c * b) as real == (x * br) * dr + (y * dr) * br;
    assert (x * br) * dr + (y * dr) * br == (x + y) * (br * dr);
    DivideOut(x + y, br * dr);
  }

  lemma ProductOfRatios(a: int, b: int, c: int, d: int)
    requires b > 0 && d > 0
    ensures b * d > 0
    ensures (a * c) as real / (b * d) as real == (a as real / b as real) * (c as real / d as real)
  {
    var x := a as real / b as real;
    var y := c as real / d as real;
    var br, dr := b as real, d as real;
    assert (b * d) as real == br * dr;
    assert (a * c) as real == (x * br) * (y * dr);
    assert (x * br) * (y * dr) == (x * y) * (br * dr);
    DivideOut(x * y, br * dr);
  }

  lemma QuotientOfRatios(a: int, b: int, c: int, d: int)
    requires b > 0 && d > 0 && c != 0
    ensures b * c != 0
    ensures c as real / d as real != 0.0
    ensures (a * d) as real / (b * c) as real == (a as real / b as real) / (c as real / d as real)
  {
    var x := a as real / b as real;
    var y := c as real / d as real;
    var br, dr := b as real, d as real;
    assert y * dr == c as real;
    assert y != 0.0;
    var q := x / y;
    assert q * y == x;
    assert (b * c) as real == br * (y * dr);
    assert (a * d) as real == (x * br) * dr;
    assert (x * br) * dr == ((q * y) * br) * dr;
    assert ((q * y) * br) * dr == q * (br * (y * dr));
    DivideOut(q, br * (y * dr));
  }

  lemma DivideOut(x: real, m: real)
    requires m != 0.0
    ensures (x * m) / m == x
  {}

  lemma SignOfRatio(a: int, b: int)
    requires b > 0
    ensures a < 0 <==> a as real / b as real < 0.0
  {
    var x := a as real / b as real;
    assert x * b as real == a as real;
  }

  lemma OrderOfRatios(a: int, b: int, c: int, d: int)
    requires b > 0 && d > 0
    ensures a * d < c * b <==> a as real / b as real < c as real / d as real
  {
    var x := a as real / b as real;
    var y := c as real / d as real;
    var br, dr := b as real, d as real;
    assert (a * d) as real == (x * br) * dr;
    assert (c * b) as real == (y * dr) * br;
    assert (x * br) * dr - (y * dr) * br == (x - y) * (br * dr);
    assert br * dr > 0.0;
  }

  lemma RoundedMagnitude(s: nat, d: int, m: int)
    requires d > 0 && m == (2 * s + d) / (2 * d)
    ensures m >= 0
    ensures -d <= 2 * (s - m * d) < d
  {
    assert 2 * s + d == (2 * d) * m + (2 * s + d) % (2 * d);
    assert (2 * d) * m == 2 * (m * d);
  }
}
