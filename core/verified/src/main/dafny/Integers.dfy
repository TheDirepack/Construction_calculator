/** Facts about whole numbers that exact fractions rest on. */
module Integers {

  function Abs(a: int): nat { if a < 0 then -a else a }

  /** Sign of `a`: -1, 0 or 1. */
  function Sign(a: int): int { if a < 0 then -1 else if a > 0 then 1 else 0 }

  ghost predicate Divides(d: int, a: int) { exists k: int :: a == k * d }

  /** Greatest common divisor, by Euclid's algorithm. GcdIsGreatest proves the name. */
  function Gcd(a: nat, b: nat): (g: nat)
    requires a > 0 || b > 0
    ensures g > 0
    decreases b
  {
    if b == 0 then a else Gcd(b, a % b)
  }

  /** The gcd is a combination of the two numbers, and divides both. */
  lemma Bezout(a: nat, b: nat) returns (x: int, y: int, p: int, q: int)
    requires a > 0 || b > 0
    ensures x * a + y * b == Gcd(a, b)
    ensures a == p * Gcd(a, b)
    ensures b == q * Gcd(a, b)
    decreases b
  {
    if b == 0 {
      x, y, p, q := 1, 0, 1, 0;
    } else {
      var x', y', p', q' := Bezout(b, a % b);
      var g := Gcd(b, a % b);
      var k := a / b;
      assert a == k * b + a % b;
      x, y := y', x' - k * y';
      calc {
        x * a + y * b;
        y' * a + (x' - k * y') * b;
        y' * a + x' * b - k * y' * b;
        { assert k * y' * b == y' * (k * b); }
        y' * a + x' * b - y' * (k * b);
        x' * b + y' * (a - k * b);
        x' * b + y' * (a % b);
        g;
      }
      p, q := k * p' + q', p';
      calc {
        p * g;
        (k * p' + q') * g;
        k * p' * g + q' * g;
        { assert k * p' * g == k * (p' * g); }
        k * b + a % b;
        a;
      }
    }
  }

  lemma {:isolate_assertions} GcdIsGreatest(a: nat, b: nat, d: nat)
    requires a > 0 || b > 0
    requires Divides(d, a) && Divides(d, b)
    ensures d <= Gcd(a, b)
    ensures Divides(Gcd(a, b), a) && Divides(Gcd(a, b), b)
  {
    var x, y, p, q := Bezout(a, b);
    var g := Gcd(a, b);
    assert Divides(g, a) by { assert a == p * g; }
    assert Divides(g, b) by { assert b == q * g; }
    var i: int :| a == i * d;
    var j: int :| b == j * d;
    var m := x * i + y * j;
    FactorCombination(x, y, i, j, d);
    assert m * d == g;
    PositiveMultiple(m, d);
  }

  lemma FactorCombination(x: int, y: int, i: int, j: int, d: int)
    ensures x * (i * d) + y * (j * d) == (x * i + y * j) * d
  {
    calc {
      x * (i * d) + y * (j * d);
      (x * i) * d + (y * j) * d;
      (x * i + y * j) * d;
    }
  }

  lemma PositiveMultiple(k: int, d: nat)
    requires k * d > 0
    ensures k * d >= d
  {
    if k <= 0 { assert k * d <= 0; }
    else { assert k * d >= d; }
  }

  /** Dividing both numbers by their gcd leaves nothing in common. */
  lemma ReducedIsCoprime(a: nat, b: nat)
    requires a > 0 || b > 0
    ensures a / Gcd(a, b) * Gcd(a, b) == a
    ensures b / Gcd(a, b) * Gcd(a, b) == b
    ensures a / Gcd(a, b) > 0 || b / Gcd(a, b) > 0
    ensures Gcd(a / Gcd(a, b), b / Gcd(a, b)) == 1
  {
    var g := Gcd(a, b);
    var x, y, p, q := Bezout(a, b);
    QuotientOf(a, p, g);
    QuotientOf(b, q, g);
    assert x * p + y * q == 1 by {
      assert (x * p + y * q) * g == x * (p * g) + y * (q * g);
      CancelFactor(x * p + y * q, 1, g);
    }
    if p == 0 && q == 0 { assert false; }
    UnitCombinationIsCoprime(p, q, x, y);
  }

  lemma UnitCombinationIsCoprime(p: nat, q: nat, x: int, y: int)
    requires p > 0 || q > 0
    requires x * p + y * q == 1
    ensures Gcd(p, q) == 1
  {
    var h := Gcd(p, q);
    var _, _, r, s := Bezout(p, q);
    assert (x * r + y * s) * h == 1 by {
      assert (x * r + y * s) * h == x * (r * h) + y * (s * h);
    }
    PositiveMultiple(x * r + y * s, h);
  }

  lemma QuotientOf(a: nat, k: int, g: nat)
    requires g > 0 && a == k * g
    ensures k >= 0 && a / g == k
  {
    if k < 0 { assert k * g < 0; }
    assert a == (a / g) * g + a % g;
    var e := a / g - k;
    assert e * g == -(a % g);
    if e > 0 { assert e * g >= g; } else if e < 0 { assert e * g <= -g; }
  }

  lemma CancelFactor(a: int, b: int, g: int)
    requires g != 0 && a * g == b * g
    ensures a == b
  {
    assert (a - b) * g == 0;
  }

  /** Two fractions in lowest terms with the same value have the same numerator and denominator. */
  lemma LowestTermsUnique(n1: int, d1: nat, n2: int, d2: nat)
    requires d1 > 0 && d2 > 0
    requires Gcd(Abs(n1), d1) == 1 && Gcd(Abs(n2), d2) == 1
    requires n1 * d2 == n2 * d1
    ensures n1 == n2 && d1 == d2
  {
    DenominatorDivides(n1, d1, n2, d2);
    DenominatorDivides(n2, d2, n1, d1);
    CancelFactor(n1, n2, d1);
  }

  lemma DenominatorDivides(n1: int, d1: nat, n2: int, d2: nat)
    requires d1 > 0 && d2 > 0
    requires Gcd(Abs(n1), d1) == 1
    requires n1 * d2 == n2 * d1
    ensures d1 <= d2
  {
    var x, y, _, _ := Bezout(Abs(n1), d1);
    var sx := if n1 < 0 then -x else x;
    assert sx * n1 + y * d1 == 1;
    var m := sx * n2 + y * d2;
    calc {
      d2;
      (sx * n1 + y * d1) * d2;
      sx * (n1 * d2) + y * d1 * d2;
      sx * (n2 * d1) + y * d1 * d2;
      { assert sx * (n2 * d1) == (sx * n2) * d1; assert y * d1 * d2 == (y * d2) * d1; }
      m * d1;
    }
    if m <= 0 { assert m * d1 <= 0; } else { assert m * d1 >= d1; }
  }
}
