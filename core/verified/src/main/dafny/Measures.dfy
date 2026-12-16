include "Rationals.dfy"

/**
 * Affine unit conversion: `shown = base * factor + offset`. Only temperature has a nonzero offset.
 * The factor is the exact definition of the unit (1 ft = 0.3048 m, 1 lb = 0.45359237 kg, …);
 * the Kotlin adapter supplies it and checks that it is nonzero.
 */
module Measures {
  import opened Rationals

  function FromBase(base: Rational, factor: Rational, offset: Rational): (r: Rational)
    requires factor.num != 0
    ensures r.Value() == base.Value() * factor.Value() + offset.Value()
  {
    Add(Mul(base, factor), offset)
  }

  function ToBase(shown: Rational, factor: Rational, offset: Rational): (r: Rational)
    requires factor.num != 0
    ensures r.Value() == (shown.Value() - offset.Value()) / factor.Value()
  {
    Div(Sub(shown, offset), factor)
  }

  lemma AffineInverse(x: real, f: real, o: real)
    requires f != 0.0
    ensures ((x * f + o) - o) / f == x
  {
    assert ((x * f + o) - o) == x * f;
    DivideOut(x, f);
  }

  /** Converting to the display unit and back returns the same exact value. */
  lemma ConversionRoundTrip(base: Rational, factor: Rational, offset: Rational)
    requires factor.num != 0
    ensures ToBase(FromBase(base, factor, offset), factor, offset) == base
  {
    var shown := FromBase(base, factor, offset);
    var back := ToBase(shown, factor, offset);
    assert back.Value() == base.Value() by { AffineInverse(base.Value(), factor.Value(), offset.Value()); }
    EqualValuesAreEqual(back, base);
  }
}
