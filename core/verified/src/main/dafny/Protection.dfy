include "Rationals.dfy"

/**
 * Overcurrent protection and derating table decisions: standard ratings next up/down, ambient
 * correction band selection, conductor-count adjustment, equipment grounding conductor sizing with
 * proportional upsizing, and the current-carrying conductor count.
 *
 * Table rows are handed in from the edition data; thresholds, ordering, caps and the count policy
 * are proven here. Edition rows, labels and notice text stay in Kotlin.
 */
module Protection {
  import opened Rationals

  datatype Optional<T> = None | Some(value: T)

  /** One ambient-correction row: whole-degree upper bound and the three insulation columns. */
  datatype AmbientBand = AmbientBand(
    maxC: nat,
    c60: Optional<Rational>,
    c75: Optional<Rational>,
    c90: Optional<Rational>
  )

  /** The table's whole-degree band for [ambient], using the current ceil bias of 1e-9. */
  function CeilingBand(ambient: Rational, slack: Rational): (k: int)
    requires slack.num >= 0
    ensures k == CeilToSteps(Sub(ambient, slack), 1)
  {
    CeilToSteps(Sub(ambient, slack), 1)
  }

  function FirstAmbientBand(bands: seq<AmbientBand>, ambient: Rational, slack: Rational, index: nat): (found: Optional<nat>)
    requires index <= |bands|
    requires slack.num >= 0
    decreases |bands| - index
    ensures found.Some? <==> exists i: nat | index <= i < |bands| ::
      CeilingBand(ambient, slack) <= bands[i].maxC
    ensures found.Some? ==> (found.value < |bands| &&
      CeilingBand(ambient, slack) <= bands[found.value].maxC)
    ensures found.None? ==> forall i: nat | index <= i < |bands| ::
      CeilingBand(ambient, slack) > bands[i].maxC
  {
    if index == |bands| then None
    else if CeilingBand(ambient, slack) <= bands[index].maxC then Some(index)
    else FirstAmbientBand(bands, ambient, slack, index + 1)
  }

  /** 0 = 60 °C, 1 = 75 °C, 2 = 90 °C. Blank cells stay absent. */
  function AmbientCell(band: AmbientBand, rating: nat): (cell: Optional<Rational>)
    requires rating < 3
    ensures if rating == 0 then cell == band.c60
          else if rating == 1 then cell == band.c75
          else cell == band.c90
  {
    if rating == 0 then band.c60
    else if rating == 1 then band.c75
    else band.c90
  }

  function AmbientFactor(bands: seq<AmbientBand>, ambient: Rational, slack: Rational, rating: nat): (factor: Optional<Rational>)
    requires rating < 3
    requires slack.num >= 0
  {
    var band := FirstAmbientBand(bands, ambient, slack, 0);
    if band.None? then None
    else AmbientCell(bands[band.value], rating)
  }

  /** [code]: `+33 °C` when the rooftop condition applies. */
  function EffectiveAmbient(ambient: Rational, adder: Rational, onRooftop: bool, exempt: bool): (value: Rational)
    ensures onRooftop && !exempt ==> value.Value() == ambient.Value() + adder.Value()
    ensures !onRooftop || exempt ==> value == ambient
  {
    if onRooftop && !exempt then Add(ambient, adder) else ambient
  }

  /** One conductor-count adjustment band; [hasTo] is false for the open-ended "and above" row. */
  datatype CountBand = CountBand(from: nat, to: nat, hasTo: bool, factor: Rational)

  predicate CountMatches(band: CountBand, count: nat)
  {
    count >= band.from && (!band.hasTo || count <= band.to)
  }

  function CountFactor(bands: seq<CountBand>, count: nat, fallback: Rational, index: nat): (factor: Rational)
    requires index <= |bands|
    decreases |bands| - index
    ensures factor == fallback || exists i: nat | index <= i < |bands| ::
      CountMatches(bands[i], count) && factor == bands[i].factor
  {
    if index == |bands| then fallback
    else if CountMatches(bands[index], count) then bands[index].factor
    else CountFactor(bands, count, fallback, index + 1)
  }

  function CountAdjustment(bands: seq<CountBand>, count: nat, fallback: Rational): (factor: Rational)
    requires |bands| > 0
    ensures factor == fallback || exists i: nat | i < |bands| ::
      CountMatches(bands[i], count) && factor == bands[i].factor
  {
    CountFactor(bands, count, fallback, 0)
  }

  /** Standard rating comparisons, with the same ±1e-9 A slack as the edition rows. */
  function FirstAtOrAbove(ratings: seq<nat>, required: Rational, slack: Rational, index: nat): (found: Optional<nat>)
    requires index <= |ratings|
    requires slack.num >= 0
    decreases |ratings| - index
    ensures found.Some? ==> (found.value < |ratings| &&
      Compare(required, Add(Whole(ratings[found.value]), slack)) <= 0)
    ensures found.None? ==> forall i: nat | index <= i < |ratings| ::
      Compare(required, Add(Whole(ratings[i]), slack)) > 0
  {
    if index == |ratings| then None
    else if Compare(required, Add(Whole(ratings[index]), slack)) <= 0 then Some(index)
    else FirstAtOrAbove(ratings, required, slack, index + 1)
  }

  function NextUp(ratings: seq<nat>, amps: Rational, slack: Rational): (found: Optional<nat>)
    requires slack.num >= 0
    ensures found.Some? ==> (found.value < |ratings| &&
      Compare(amps, Add(Whole(ratings[found.value]), slack)) <= 0)
    ensures found.None? ==> forall i: nat | i < |ratings| ::
      Compare(amps, Add(Whole(ratings[i]), slack)) > 0
  {
    FirstAtOrAbove(ratings, amps, slack, 0)
  }

  /** The last rating at or below [amps], from the end so a duplicate row keeps the later one. */
  function LastAtOrBelow(ratings: seq<nat>, amps: Rational, slack: Rational, index: int): (found: Optional<nat>)
    requires -1 <= index < |ratings|
    requires slack.num >= 0
    decreases index + 1
    ensures found.Some? ==> (0 <= found.value < |ratings| &&
      Compare(Whole(ratings[found.value]), Add(amps, slack)) <= 0)
    ensures found.None? ==> forall i: nat | i < index + 1 ::
      Compare(Whole(ratings[i]), Add(amps, slack)) > 0
  {
    if index < 0 then None
    else if Compare(Whole(ratings[index]), Add(amps, slack)) <= 0 then Some(index as nat)
    else LastAtOrBelow(ratings, amps, slack, index - 1)
  }

  function NextDown(ratings: seq<nat>, amps: Rational, slack: Rational): (found: Optional<nat>)
    requires |ratings| > 0
    requires slack.num >= 0
    ensures found.Some? ==> (0 <= found.value < |ratings| &&
      Compare(Whole(ratings[found.value]), Add(amps, slack)) <= 0)
    ensures found.None? ==> forall i: nat | i < |ratings| ::
      Compare(Whole(ratings[i]), Add(amps, slack)) > 0
  {
    LastAtOrBelow(ratings, amps, slack, |ratings| - 1)
  }

  /** One equipment grounding conductor row: OCPD not exceeding [maxOcpd], copper and aluminum. */
  datatype EgcRow = EgcRow(maxOcpd: nat, copper: nat, aluminum: nat)

  function FirstEgc(rows: seq<EgcRow>, ocpd: nat, index: nat): (found: Optional<nat>)
    requires index <= |rows|
    decreases |rows| - index
    ensures found.Some? ==> found.value < |rows| && ocpd <= rows[found.value].maxOcpd
    ensures found.None? ==> forall i: nat | index <= i < |rows| :: ocpd > rows[i].maxOcpd
  {
    if index == |rows| then None
    else if ocpd <= rows[index].maxOcpd then Some(index)
    else FirstEgc(rows, ocpd, index + 1)
  }

  /** Minimum equipment grounding conductor circular mils for [ocpd], by copper or aluminum. */
  function EgcSize(rows: seq<EgcRow>, ocpd: nat, copper: bool): (size: Optional<nat>)
    requires |rows| > 0
    ensures size.Some? ==>
      ((exists i: nat | i < |rows| ::
        (ocpd <= rows[i].maxOcpd &&
         size.value == (if copper then rows[i].copper else rows[i].aluminum))))
    ensures size.None? ==> forall i: nat | i < |rows| :: ocpd > rows[i].maxOcpd
  {
    var row := FirstEgc(rows, ocpd, 0);
    if row.None? then None
    else Some(if copper then rows[row.value].copper else rows[row.value].aluminum)
  }

  /** First circular-mil value at or above [needed]; None when even the largest is smaller. */
  function FirstKeyAtLeast(keys: seq<nat>, needed: Rational, index: nat): (found: Optional<nat>)
    requires index <= |keys|
    decreases |keys| - index
    ensures found.Some? ==> (found.value < |keys| &&
      Compare(Sub(Whole(keys[found.value]), needed), Whole(0)) >= 0)
    ensures found.None? ==> forall i: nat | index <= i < |keys| ::
      Compare(Sub(Whole(keys[i]), needed), Whole(0)) < 0
  {
    if index == |keys| then None
    else if Compare(Sub(Whole(keys[index]), needed), Whole(0)) >= 0 then Some(index)
    else FirstKeyAtLeast(keys, needed, index + 1)
  }

  /**
   * 250.122(B): if ungrounded conductors are upsized, the EGC is first size whose circular-mil
   * area meets the proportional area, never above the ungrounded conductor. Missing rows stay
   * absent, and a table below the base returns the base.
   */
  function EgcSizeWithUpsize(rows: seq<EgcRow>, ocpd: nat, copper: bool,
                            keys: seq<nat>, minimum: nat, actual: nat,
                            slack: Rational): (size: Optional<nat>)
    requires |rows| > 0 && |keys| > 0
    requires minimum > 0 && actual > 0
    requires slack.num >= 0
    ensures size.Some? ==> size.value <= actual || actual <= minimum
  {
    var row := FirstEgc(rows, ocpd, 0);
    if row.None? then None
    else
      var base := if copper then rows[row.value].copper else rows[row.value].aluminum;
      if actual <= minimum then Some(base)
      else
        var ratio := Div(Whole(actual), Whole(minimum));
        var needed := Mul(Whole(base), ratio);
        var selected := FirstKeyAtLeast(keys, Sub(needed, slack), 0);
        if selected.None? then Some(actual)
        else
          var key := keys[selected.value];
          Some(if key > actual then actual else key)
  }

  /**
   * 0 = single-phase, 1 = wye, 2 = delta. Hot conductors are clamped to 1..3, a 1-pole neutral
   * counts, a 4-wire wye neutral counts, a nonlinear-load neutral counts, and EGCs never count.
   */
  function CurrentCarrying(poles: int, hasNeutral: bool, system: nat, nonlinear: bool): (count: nat)
    requires 0 <= system <= 2
    ensures 1 <= count <= 4
  {
    var hots := ClampPoles(poles);
    if !hasNeutral || system == 2 then (if hots == 1 && hasNeutral then 2 else hots)
    else
      hots + (if hots == 1 then 1
              else if hots == 2 then (if system == 1 || nonlinear then 1 else 0)
              else (if nonlinear then 1 else 0))
  }

  function ClampPoles(poles: int): (hots: nat)
    ensures 1 <= hots <= 3
  {
    if poles < 1 then 1 else if poles > 3 then 3 else poles as nat
  }
}