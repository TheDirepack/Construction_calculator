include "JavaMath.dfy"

module Roots {
  import opened Rationals
  import opened Integers
  import JavaMath

  /** Integer square root. Each Newton step preserves the upper bound on all feasible roots. */
  function FloorRoot(n: nat): (r: nat)
    ensures r * r <= n < (r + 1) * (r + 1)
  {
    if n == 0 then 0 else Newton(n, InitialBound(n))
  }

  function InitialBound(n: nat): (hi: nat)
    requires n > 0
    ensures hi > 0 && n < (hi + 1) * (hi + 1)
  {
    FindBound(n, n, 1)
  }

  function {:isolate_assertions} FindBound(n: nat, small: nat, scale: nat): (hi: nat)
    requires scale > 0 && n < (small + 1) * (scale * scale)
    ensures hi > 0 && n < (hi + 1) * (hi + 1)
    decreases small
  {
    if small < 4 then
      MultiplyOrder(small + 1, 4, scale * scale);
      assert 4 * (scale * scale) == (2 * scale) * (2 * scale);
      2 * scale - 1
    else
      var next := small / 4;
      assert small == 4 * next + small % 4;
      MultiplyOrder(small + 1, 4 * (next + 1), scale * scale);
      assert (next + 1) * ((2 * scale) * (2 * scale)) == (4 * (next + 1)) * (scale * scale);
      FindBound(n, next, scale * 2)
  }

  function Newton(n: nat, x: nat): (r: nat)
    requires n > 0 && x > 0 && n < (x + 1) * (x + 1)
    ensures r * r <= n < (r + 1) * (r + 1)
    decreases x
  {
    if x * x <= n then x
    else
      var next := (x + n / x) / 2;
      assert 0 < next < x by {
        assert n == x * (n / x) + n % x;
        if n / x >= x { assert x * (n / x) >= x * x; }
        if x == 1 { assert false; }
      }
      assert n < (next + 1) * (next + 1) by {
        if (next + 1) * (next + 1) <= n {
          NewtonKeepsRoots(n, x, next + 1);
        }
      }
      Newton(n, next)
  }

  lemma {:isolate_assertions} NewtonKeepsRoots(n: nat, x: nat, y: nat)
    requires x > 0 && y * y <= n
    ensures y <= (x + n / x) / 2
  {
    SquareGap(n, x, y);
    var q := n / x;
    QuotientUpper(n, x, q);
    assert x * x + (q + 1) * x == (x + q + 1) * x;
    if 2 * y > x + q {
      MultiplyOrder(x + q + 1, 2 * y, x);
    }
  }

  lemma SquareGap(n: nat, x: nat, y: nat)
    requires y * y <= n
    ensures (2 * y) * x <= x * x + n
  {
    assert x * x - (2 * y) * x + y * y == (x - y) * (x - y);
    assert (x - y) * (x - y) >= 0 by {
      if x < y { assert x - y < 0; }
    }
  }

  lemma QuotientUpper(n: nat, x: nat, q: nat)
    requires x > 0 && q == n / x
    ensures n < (q + 1) * x
  {
    assert n == q * x + n % x;
  }

  lemma MultiplyOrder(a: int, b: int, factor: nat)
    requires a <= b
    ensures a * factor <= b * factor
  {
    assert (b - a) * factor >= 0;
    assert (b - a) * factor == b * factor - a * factor;
  }

  /** Perfect rational squares are evaluated exactly. Other roots use the JVM boundary. */
  function {:isolate_assertions} Sqrt(a: Rational): (r: Rational)
    requires a.num >= 0
    ensures r.num >= 0
    ensures a.num == 0 ==> r.num == 0
    ensures r.Value() * r.Value() == a.Value() <==>
      FloorRoot(a.num) * FloorRoot(a.num) == a.num && FloorRoot(a.den) * FloorRoot(a.den) == a.den
  {
    var n := FloorRoot(a.num);
    var d := FloorRoot(a.den);
    if n * n == a.num && d * d == a.den then
      var r := Of(n, d);
      ExactRoot(a.num, a.den, n, d);
      assert r.num >= 0 by { if r.num < 0 { assert r.num * d < 0; } }
      assert a.num == 0 ==> r.num == 0 by {
        if a.num == 0 { assert n == 0; CancelFactor(r.num, 0, d); }
      }
      r
    else
      var r := JavaMath.SqrtApprox(a);
      NonSquare(a, r, n, d);
      r
  }

  lemma ExactRoot(a: nat, b: nat, n: nat, d: nat)
    requires b > 0 && a == n * n && b == d * d
    ensures d > 0
    ensures (n as real / d as real) * (n as real / d as real) == a as real / b as real
  {
    ProductOfRatios(n, d, n, d);
  }

  lemma SquareOrder(x: nat, y: nat)
    requires x <= y
    ensures x * x <= y * y
    ensures x < y ==> x * x < y * y
  {
    assert y * y - x * x == (y - x) * (y + x);
    MultiplyOrder(0, y - x, y + x);
    if x < y { MultiplyOrder(1, y + x, y - x); }
  }

  lemma {:isolate_assertions} CoprimeSquares(n: nat, d: nat)
    requires d > 0 && Gcd(n, d) == 1
    ensures Gcd(n * n, d * d) == 1
  {
    var x, y, _, _ := Bezout(n, d);
    var u, v := x * n, y * d;
    CubeCombination(u, v);
    var c, e := x * x * (u + 3 * v), y * y * (3 * u + v);
    SquareFactor(x, n, u + 3 * v);
    SquareFactor(y, d, 3 * u + v);
    UnitCombinationIsCoprime(n * n, d * d, c, e);
  }

  lemma CubeCombination(u: int, v: int)
    requires u + v == 1
    ensures (u * u * (u + 3 * v)) + (v * v * (3 * u + v)) == 1
  {
    assert (u + v) * (u + v) * (u + v) ==
      (u * u * (u + 3 * v)) + (v * v * (3 * u + v));
  }

  lemma SquareFactor(x: int, n: int, k: int)
    ensures (x * x * k) * (n * n) == (x * n) * (x * n) * k
  {
    calc {
      (x * x * k) * (n * n);
      ((x * x) * (n * n)) * k;
      (x * n) * (x * n) * k;
    }
  }

  lemma NonSquare(a: Rational, r: Rational, n: nat, d: nat)
    requires a.num >= 0 && r.num >= 0
    requires n * n <= a.num < (n + 1) * (n + 1)
    requires d * d <= a.den < (d + 1) * (d + 1)
    requires n * n != a.num || d * d != a.den
    ensures r.Value() * r.Value() != a.Value()
  {
    if r.Value() * r.Value() == a.Value() {
      CoprimeSquares(r.num, r.den);
      ProductOfRatios(r.num, r.den, r.num, r.den);
      var square: Rational := Fraction(r.num * r.num, r.den * r.den);
      EqualValuesAreEqual(a, square);
      RootIsUnique(a.num, n, r.num);
      RootIsUnique(a.den, d, r.den);
    }
  }

  lemma RootIsUnique(a: nat, lo: nat, r: nat)
    requires lo * lo <= a < (lo + 1) * (lo + 1) && r * r == a
    ensures lo == r
  {
    if r > lo { SquareOrder(lo + 1, r); }
    if r < lo { SquareOrder(r, lo); }
  }
}
