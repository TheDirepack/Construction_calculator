include "Rationals.dfy"

/**
 * The numeric parts of display formatting: rounding a length to a fraction step, splitting it
 * into feet, whole inches and a reduced fraction, comparing the shown value with the exact one,
 * and building exact inches from typed literal components or from metric units.
 *
 * Text (symbols, spaces, minus signs, fixed decimal places) stays in Kotlin.
 */
module Formats {
  import opened Rationals
  import opened Integers

  /// 0 = nearest (ties away from zero), 1 = toward positive infinity, 2 = toward negative infinity.
  function Round(a: Rational, steps: int, mode: int): (k: int)
    requires steps > 0 && 0 <= mode <= 2
    ensures mode == 0 ==> IsNearest(a.num * steps, a.den, k)
    ensures mode == 1 ==> (k - 1) * a.den < a.num * steps <= k * a.den
    ensures mode == 2 ==> k * a.den <= a.num * steps < (k + 1) * a.den
  {
    if mode == 0 then RoundToSteps(a, steps)
    else if mode == 1 then CeilToSteps(a, steps)
    else FloorToSteps(a, steps)
  }

  /** A length broken into whole units and a reduced fraction of one, all measured downward from zero. */
  datatype Parts = Parts(sign: int, feet: nat, inches: nat, numerator: nat, denominator: nat)

  /**
   * Splits [k] steps of size `1/steps` into feet, inches and a fraction.
   * The parts add back up to |k| steps, and the fraction is reduced unless it is zero.
   */
  function {:isolate_assertions} Split(k: int, steps: int, withFeet: bool): (parts: Parts)
    requires steps > 0
    ensures parts.sign == Sign(k)
    ensures parts.denominator > 0 && parts.numerator < parts.denominator
    ensures parts.numerator == 0 ==> parts.denominator == steps
    ensures parts.numerator != 0 ==> Gcd(parts.numerator, parts.denominator) == 1
    ensures if withFeet then parts.inches < 12 else parts.feet == 0
    ensures Abs(k) * parts.denominator ==
      ((parts.feet * 12 + parts.inches) * parts.denominator + parts.numerator) * steps
  {
    var total := Abs(k);
    var whole := total / steps;
    var tail := total % steps;
    var feet := if withFeet then whole / 12 else 0;
    var inches := if withFeet then whole % 12 else whole;
    var fraction := if tail == 0 then Fraction(0, steps) else Of(tail, steps);
    assert total == whole * steps + tail;
    assert whole == feet * 12 + inches;
    assert fraction.num * steps == tail * fraction.den;
    assert 0 <= fraction.num < fraction.den by {
      if fraction.num >= fraction.den { Nondecreasing(fraction.den, fraction.num, steps); }
      Nondecreasing(tail + 1, steps, fraction.den);
      if fraction.num < 0 { assert fraction.num * steps < 0; }
    }
    Parts(Sign(k), feet, inches, fraction.num, fraction.den)
  }

  lemma Nondecreasing(a: int, b: int, k: nat)
    requires a <= b
    ensures a * k <= b * k
  {
    assert (b - a) * k >= 0;
    assert (b - a) * k == b * k - a * k;
  }

  /** -1, 0 or 1 as the shown value `k/steps` is below, equal to or above the exact value [a]. */
  function RoundedDirection(a: Rational, steps: int, k: int): (sign: int)
    requires steps > 0
    ensures sign == Compare(Of(k, steps), a)
  {
    OrderOfRatios(k, steps, a.num, a.den);
    OrderOfRatios(a.num, a.den, k, steps);
    Sign(k * a.den - a.num * steps)
  }

  /// Exactly 25.4 mm per inch, and 12 inches per foot.
  const MillimetersPerInch: Rational := Of(254, 10)

  /** Treated as a length: feet, whole inches and an inch fraction, added into exact inches. */
  function InchesFromImperial(feet: Rational, inches: Rational, fraction: Rational): (a: Rational)
    ensures a.Value() == feet.Value() * 12.0 + inches.Value() + fraction.Value()
  {
    Add(Mul(feet, Whole(12)), Add(inches, fraction))
  }

  /** Treated as a metric length: [amount] times the unit's millimeters, in exact inches. */
  function InchesFromMetric(amount: Rational, millimetersPerUnit: int): (a: Rational)
    requires millimetersPerUnit > 0
    ensures a.Value() * 25.4 == amount.Value() * millimetersPerUnit as real
  {
    Div(Mul(amount, Whole(millimetersPerUnit)), MillimetersPerInch)
  }

  /** [amount] inches raised to [power], in millimeters raised to the same power. */
  function ToMillimeters(amount: Rational, power: nat): (a: Rational)
    ensures a.Value() == amount.Value() * RealPower(25.4, power)
  {
    Scaled(amount, MillimetersPerInch, power)
  }

  function Scaled(amount: Rational, scale: Rational, power: nat): (a: Rational)
    ensures a.Value() == amount.Value() * RealPower(scale.Value(), power)
  {
    if power == 0 then amount else Mul(scale, Scaled(amount, scale, power - 1))
  }

  ghost function RealPower(x: real, power: nat): real
  {
    if power == 0 then 1.0 else x * RealPower(x, power - 1)
  }

  /// 0 asks for auto, otherwise the unit's whole millimeters: 1, 10 or 1000.
  function MetricUnit(mm: Rational, requested: int): (unit: int)
    requires requested in {0, 1, 10, 1000}
    ensures requested != 0 ==> unit == requested
    ensures requested == 0 ==>
      unit == (if -1000.0 < mm.Value() < 1000.0 then 1 else 1000)
  {
    if requested != 0 then requested
    else if Compare(AbsValue(mm), Whole(1000)) < 0 then 1 else 1000
  }

  datatype MetricLength = MetricLength(amount: Rational, millimetersPerUnit: int)

  /**
   * [inches] rounded to [tenths] of a millimeter, expressed in the requested unit
   * (1 = mm, 10 = cm, 1000 = m; 0 = automatic from the rounded size).
   */
  function {:isolate_assertions} LengthDisplay(inches: Rational, requested: int, tenths: int): (r: MetricLength)
    requires requested in {0, 1, 10, 1000} && tenths in {1, 5, 10}
    ensures r.millimetersPerUnit in {1, 10, 1000}
    ensures requested != 0 ==> r.millimetersPerUnit == requested
    ensures r.amount.Value() * (r.millimetersPerUnit as real) ==
      RoundToSteps(ToMillimeters(inches, 1), 10 / tenths) as real / (10 / tenths) as real
    ensures requested == 0 ==>
      (r.millimetersPerUnit ==
        (if -1000.0 < r.amount.Value() * (r.millimetersPerUnit as real) < 1000.0 then 1 else 1000))
  {
    var mm := ToMillimeters(inches, 1);
    var steps := 10 / tenths;
    assert steps > 0;
    var rounded := Of(RoundToSteps(mm, steps), steps);
    var unit := MetricUnit(rounded, requested);
    MetricLength(Div(rounded, Whole(unit)), unit)
  }

  datatype MetricAmount = MetricAmount(amount: Rational, useMeters: bool)

  /** Square inches as mm² below 10000, otherwise m²; [amount] is in the chosen unit. */
  function AreaDisplay(squareInches: Rational): (r: MetricAmount)
    ensures r.useMeters <==> AbsValue(ToMillimeters(squareInches, 2)).Value() >= 10000.0
    ensures r.amount.Value() * (if r.useMeters then 1000000.0 else 1.0) == squareInches.Value() * 645.16
  {
    var mm := ToMillimeters(squareInches, 2);
    if Compare(AbsValue(mm), Whole(10000)) >= 0 then
      MetricAmount(Div(mm, Whole(1000000)), true)
    else MetricAmount(mm, false)
  }

  /** Cubic inches as liters below 100, otherwise m³; [amount] is in the chosen unit. */
  function VolumeDisplay(cubicInches: Rational): (r: MetricAmount)
    ensures r.useMeters <==> AbsValue(ToMillimeters(cubicInches, 3)).Value() >= 100000000.0
    ensures r.amount.Value() * (if r.useMeters then 1000.0 else 1.0) == cubicInches.Value() * 0.016387064
  {
    var liters := Div(ToMillimeters(cubicInches, 3), Whole(1000000));
    if Compare(AbsValue(liters), Whole(100)) >= 0 then
      MetricAmount(Div(liters, Whole(1000)), true)
    else MetricAmount(liters, false)
  }
}
