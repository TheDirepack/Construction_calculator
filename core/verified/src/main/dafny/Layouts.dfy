include "Triangles.dfy"

module Layouts {
  import opened Rationals
  import opened Triangles

  datatype Optional<T> = None | Some(value: T)

  datatype Layout = Layout(usable: Rational, spacing: Rational, marks: seq<Rational>,
                           remainder: Rational, truncated: bool)

  function Min(a: nat, b: nat): (n: nat)
    ensures n <= a && n <= b && (n == a || n == b)
  {
    if a <= b then a else b
  }

  function Position(start: Rational, step: Rational, i: nat): (r: Rational)
    ensures r.Value() == start.Value() + (i as real) * step.Value()
  {
    Add(start, Mul(Whole(i), step))
  }

  /**
   * Built by appending one mark at a time rather than with a `seq` comprehension: the comprehension
   * compiles to a runtime helper that calls `BigInteger.intValueExact`, which Android only has
   * from API 31 while this app supports API 26.
   */
  function Marks(start: Rational, step: Rational, count: nat): (marks: seq<Rational>)
    decreases count
    ensures |marks| == count
    ensures forall i: nat | i < count :: marks[i].Value() == start.Value() + (i as real) * step.Value()
  {
    if count == 0 then []
    else Marks(start, step, count - 1) + [Position(start, step, count - 1)]
  }

  function {:isolate_assertions} Regular(span: Rational, step: Rational, start: Rational, end: Rational,
                                         limit: nat): (r: Optional<Layout>)
    requires limit > 0 && step.num > 0
    ensures r.None? <==> span.Value() < start.Value() + end.Value()
    ensures r.Some? ==>
      && r.value.usable.Value() == span.Value() - start.Value() - end.Value()
      && r.value.spacing == step
      && 1 <= |r.value.marks| <= limit
      && (forall i: nat | i < |r.value.marks| ::
           r.value.marks[i].Value() == start.Value() + (i as real) * step.Value())
      && r.value.remainder.Value() == span.Value() - end.Value() -
           r.value.marks[|r.value.marks| - 1].Value()
      && r.value.remainder.Value() >= 0.0
      && (r.value.truncated <==> r.value.usable.Value() >= (limit as real) * step.Value())
      && (!r.value.truncated ==> r.value.remainder.Value() < step.Value())

  {
    var usable := Sub(Sub(span, start), end);
    NonnegativeValue(usable);
    if usable.num < 0 then None
    else
      var ratio := Div(usable, step);
      var last := FloorToSteps(ratio, 1);
      FloorValue(ratio, last);
      NonnegativeValue(step);
      assert step.Value() > 0.0;
      assert ratio.Value() >= 0.0 by {
        assert ratio.Value() * step.Value() == usable.Value();
      }
      assert last >= 0 by { if last < 0 { assert (last + 1) as real <= 0.0; } }
      var count := Min(last + 1, limit);
      var remainder := Sub(usable, Mul(Whole(count - 1), step));
      NonnegativeValue(remainder);
      var truncated := last + 1 > limit;
      RegularRemainder(ratio.Value(), step.Value(), usable.Value(), last, count, limit);
      assert remainder.Value() == usable.Value() - ((count - 1) as real) * step.Value();
      Some(Layout(usable, step, Marks(start, step, count), remainder, truncated))
  }

  lemma RegularRemainder(ratio: real, step: real, usable: real, last: nat, count: nat, limit: nat)
    requires step > 0.0 && ratio * step == usable
    requires last as real <= ratio < (last + 1) as real
    requires count == Min(last + 1, limit) && limit > 0
    ensures 0.0 <= usable - ((count - 1) as real) * step
    ensures (last + 1 > limit) <==> usable >= (limit as real) * step
    ensures last + 1 <= limit ==> usable - ((count - 1) as real) * step < step
  {
    assert (count - 1) as real <= ratio;
    ScaleOrder((count - 1) as real, ratio, step);
    if last + 1 <= limit {
      assert count == last + 1;
      ScaleOrder(ratio, (last + 1) as real, step);
      ScaleOrder(ratio, limit as real, step);
      assert (last as real) * step + step == ((last + 1) as real) * step;
    } else {
      ScaleOrder(limit as real, ratio, step);
    }
  }

  lemma ScaleOrder(a: real, b: real, k: real)
    requires a <= b && k > 0.0
    ensures a * k <= b * k
    ensures a < b ==> a * k < b * k
  {
    if a < b {
      assert (b - a) * k > 0.0;
      assert (b - a) * k == b * k - a * k;
    }
  }

  lemma FloorValue(a: Rational, i: int)
    requires i * a.den <= a.num < (i + 1) * a.den
    ensures i as real <= a.Value() < (i + 1) as real
  {
    OrderOfRatios(a.num, a.den, i, 1);
    OrderOfRatios(a.num, a.den, i + 1, 1);
  }

  function Equal(span: Rational, spaces: nat, start: Rational, end: Rational, limit: nat): (r: Optional<Layout>)
    requires limit > 0
    ensures r.None? <==>
      span.Value() < start.Value() + end.Value() ||
      (spaces > 0 && span.Value() == start.Value() + end.Value())
    ensures r.Some? ==>
      && r.value.usable.Value() == span.Value() - start.Value() - end.Value()
      && |r.value.marks| == Min(spaces + 1, limit)
      && r.value.truncated == (spaces + 1 > limit)
      && (spaces == 0 ==>
            r.value.marks[0].Value() * 2.0 == start.Value() + (span.Value() - end.Value()))
      && (spaces > 0 ==>
            r.value.spacing.Value() * (spaces as real) == r.value.usable.Value() &&
            (forall i: nat | i < |r.value.marks| ::
              r.value.marks[i].Value() == start.Value() + (i as real) * r.value.spacing.Value()))
  {
    var usable := Sub(Sub(span, start), end);
    NonnegativeValue(usable);
    if usable.num < 0 || (spaces > 0 && usable.num == 0) then None
    else if spaces == 0 then
      var center := Add(start, Div(usable, Whole(2)));
      Some(Layout(usable, usable, [center], Whole(0), false))
    else
      var step := Div(usable, Whole(spaces));
      var count := Min(spaces + 1, limit);
      Some(Layout(usable, step, Marks(start, step, count), Whole(0), spaces + 1 > limit))
  }

  datatype Stair = Stair(risers: nat, riser: Rational, treads: nat, run: Rational,
                         stringer: Rational, step: Rational, comfort: Rational)

  ghost predicate AutoRisers(ratio: Rational, count: nat)
  {
    IsNearest(ratio.num, ratio.den, count) ||
    (count == 1 && IsNearest(ratio.num, ratio.den, 0))
  }

  function Stairs(rise: Rational, target: Rational, tread: Rational,
                  overrideCount: Optional<nat>, cap: nat, flush: bool): (r: Optional<Stair>)
    requires rise.num > 0 && target.num > 0 && tread.num > 0 && cap > 0
    ensures r.Some? ==>
      && 1 <= r.value.risers <= cap
      && (overrideCount.Some? ==> r.value.risers == overrideCount.value)
      && (overrideCount.None? ==> AutoRisers(Div(rise, target), r.value.risers))
      && FitsStair(rise, tread, flush, r.value)
  {
    var ratio := Div(rise, target);
    NonnegativeValue(ratio);
    var required := if overrideCount.Some? then overrideCount.value else RoundToSteps(ratio, 1);
    assert required >= 0 by {
      if required < 0 { assert required * ratio.den <= -ratio.den; }
    }
    if required > cap || (overrideCount.Some? && required == 0) then None
    else Some(BuildStair(rise, tread, if required < 1 then 1 else required, flush))
  }

  ghost predicate FitsStair(rise: Rational, tread: Rational, flush: bool, stair: Stair)
    requires stair.risers > 0
  {
    && stair.riser == PerStep(rise, stair.risers)
    && stair.treads == (if flush then stair.risers else stair.risers - 1)
    && stair.run == Total(tread, stair.treads)
    && stair.step == Hypotenuse(stair.riser, tread)
    && stair.stringer == Hypotenuse(rise, stair.run)
    && stair.comfort == Comfort(stair.riser, tread)
  }

  function BuildStair(rise: Rational, tread: Rational, risers: nat, flush: bool): (r: Stair)
    requires risers > 0
    ensures r.risers == risers
    ensures FitsStair(rise, tread, flush, r)
  {
    var treads := if flush then risers else risers - 1;
    var riser := PerStep(rise, risers);
    var run := Total(tread, treads);
    Stair(risers, riser, treads, run, Hypotenuse(rise, run), Hypotenuse(riser, tread), Comfort(riser, tread))
  }

  opaque function Comfort(riser: Rational, tread: Rational): (r: Rational)
    ensures r.Value() == 2.0 * riser.Value() + tread.Value()
  {
    Add(Mul(Whole(2), riser), tread)
  }

  opaque function PerStep(total: Rational, count: nat): (r: Rational)
    requires count > 0
    ensures r.Value() * (count as real) == total.Value()
  {
    var divisor := Whole(count);
    var result := Div(total, divisor);
    RecoverProduct(total.Value(), result.Value(), count as real);
    result
  }

  lemma RecoverProduct(total: real, piece: real, count: real)
    requires count > 0.0 && piece == total / count
    ensures piece * count == total
  {}

  opaque function Total(piece: Rational, count: nat): (r: Rational)
    ensures r.Value() == piece.Value() * (count as real)
  {
    Mul(piece, Whole(count))
  }
}
