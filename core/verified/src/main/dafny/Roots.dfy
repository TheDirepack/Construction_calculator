include "Rationals.dfy"

module Roots {
  import opened Rationals
  import opened Integers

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

  const Steps: nat := 18446744073709551616 // 2^64

  /** r is no larger than the true root, with relative error below 2^-64. */
  ghost predicate WithinRootBound(a: real, r: real) {
    && 0.0 <= r
    && r * r <= a
    && (a > 0.0 ==> a < (r * (1.0 + 1.0 / (Steps as real))) * (r * (1.0 + 1.0 / (Steps as real))))
  }

  function {:isolate_assertions} Sqrt(a: Rational): (r: Rational)
    requires a.num >= 0
    ensures WithinRootBound(a.Value(), r.Value())
    ensures a.num == 0 ==> r.num == 0
    ensures a.num > 0 ==> r.num > 0
    ensures r.Value() * r.Value() == a.Value() <==>
      FloorRoot(a.num) * FloorRoot(a.num) == a.num && FloorRoot(a.den) * FloorRoot(a.den) == a.den
  {
    var n := FloorRoot(a.num);
    var d := FloorRoot(a.den);
    if n * n == a.num && d * d == a.den then
      var r := Of(n, d);
      ExactRoot(a.num, a.den, n, d);
      r
    else
      var k := FloorRoot(a.num * a.den * Steps * Steps);
      var r := Of(k, a.den * Steps);
      assert a.num > 0 by {
        if a.num == 0 {
          assert Gcd(0, a.den) == a.den;
          assert a.den == 1;
          RootIsUnique(0, n, 0);
          RootIsUnique(1, d, 1);
        }
      }
      Approximation(a.num, a.den, k);
      NonSquare(a, r, n, d);
      r
  }

  lemma ExactRoot(a: nat, b: nat, n: nat, d: nat)
    requires b > 0 && a == n * n && b == d * d
    ensures d > 0
    ensures (n as real / d as real) * (n as real / d as real) == a as real / b as real
    ensures WithinRootBound(a as real / b as real, n as real / d as real)
  {
    ProductOfRatios(n, d, n, d);
    var v := n as real / d as real;
    if a > 0 { assert v > 0.0; }
  }

  lemma {:isolate_assertions} Approximation(a: nat, b: nat, k: nat)
    requires a > 0 && b > 0
    requires k * k <= a * b * Steps * Steps < (k + 1) * (k + 1)
    ensures k > 0
    ensures WithinRootBound(a as real / b as real, k as real / (b * Steps) as real)
  {
    assert k >= Steps by {
      if k < Steps {
        SquareOrder(k + 1, Steps);
        assert a * b >= 1;
        MultiplyOrder(1, a * b, Steps * Steps);
        assert (a * b) * (Steps * Steps) == a * b * Steps * Steps;
      }
    }
    var d := b * Steps;
    assert b * (a * b * Steps * Steps) == a * (d * d);
    MultiplyOrder(k * k, a * b * Steps * Steps, b);
    assert (k * k) * b <= a * (d * d);
    assert a * (d * d) < ((k + 1) * (k + 1)) * b by {
      var lo := a * b * Steps * Steps;
      var hi := (k + 1) * (k + 1);
      MultiplyOrder(lo + 1, hi, b);
      assert (lo + 1) * b > lo * b;
    }
    ProductOfRatios(k, d, k, d);
    ProductOfRatios(k + 1, d, k + 1, d);
    OrderOfRatios(a, b, k * k, d * d);
    OrderOfRatios((k + 1) * (k + 1), d * d, a, b);
    OrderOfRatios(a, b, (k + 1) * (k + 1), d * d);
    var r := k as real / d as real;
    var next := (k + 1) as real / d as real;
    assert r * r <= a as real / b as real < next * next;
    ProductOfRatios(k, d, Steps + 1, Steps);
    OrderOfRatios(k * (Steps + 1), d * Steps, k + 1, d);
    assert k * (Steps + 1) * d >= (k + 1) * (d * Steps) by {
      MultiplyOrder(Steps, k, d);
      assert k * (Steps + 1) * d - (k + 1) * (d * Steps) == (k - Steps) * d;
    }
    assert next <= r * (1.0 + 1.0 / (Steps as real));
    assert 0.0 <= r && 0.0 <= next;
    RealSquareOrder(next, r * (1.0 + 1.0 / (Steps as real)));
  }

  lemma RealSquareOrder(x: real, y: real)
    requires 0.0 <= x <= y
    ensures x * x <= y * y
  {
    assert y * y - x * x == (y - x) * (y + x);
    assert (y - x) * (y + x) >= 0.0;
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
