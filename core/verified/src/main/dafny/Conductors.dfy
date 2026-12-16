include "Rationals.dfy"

/**
 * Conductor table lookups: table-basis material, ordered ampacity cells, the smallest rated
 * conductor at a required current, the material/stranding fallback for Table 8, and the nearest
 * listed conductor by circular mils.
 *
 * Table values are handed in from the app's edition data. Selection, ordering and the mantissa
 * decisions are proven here; the edition rows, labels and display stay in Kotlin.
 */
module Conductors {
  import opened Rationals

  datatype Optional<T> = None | Some(value: T)

  /**
   * The material whose table column stands in for [material]. Coated copper still has its own
   * Table 8 resistance column, so [TableBasis] is for tables without one. Channels 0, 1 and 2 are
   * copper, coated copper and aluminum after [ResistanceChannel].
   */
  function TableBasis(material: nat): (basis: nat)
    requires material < 4
    ensures material <= 1 ==> basis == 0
    ensures material >= 2 ==> basis == 1
  {
    if material <= 1 then 0 else 1
  }

  /** Copper basis for copper and coated copper; aluminum basis for aluminum and CCA. */
  function IsCopper(material: nat): (copper: bool)
    requires material < 4
    ensures copper == (TableBasis(material) == 0)
  {
    TableBasis(material) == 0
  }

  /** The Table 8 column for [material] (copper, coated copper, aluminum or CCA as aluminum). */
  function ResistanceChannel(material: nat): (channel: nat)
    requires material < 4
    ensures material <= 1 ==> channel == material
    ensures material >= 2 ==> channel == 2
  {
    if material <= 1 then material else 2
  }

  datatype Cell = Blank | Rated(amps: nat)

  /** True when the printed cell has a value the app uses (positive). */
  predicate RatedCell(cell: Cell) {
    cell.Rated?
  }

  /** Size indexes with a rated cell, in table order. Blank and nonpositive cells are skipped. */
  function RatedSizes(cells: seq<Cell>, index: nat): (sizes: seq<nat>)
    requires index <= |cells|
    decreases |cells| - index
    ensures |sizes| <= |cells| - index
    ensures forall k: nat | k < |sizes| :: index <= sizes[k] < |cells|
    ensures forall i, j: nat | 0 <= i < j < |sizes| :: sizes[i] < sizes[j]
  {
    if index == |cells| then []
    else
      var rest := RatedSizes(cells, index + 1);
      if RatedCell(cells[index]) then [index] + rest else rest
  }

  /** True when [required] is within the current slack of [amps]. */
  function Meets(amps: nat, required: Rational, slack: Rational): (met: bool)
    requires slack.num >= 0
    ensures met <==> Compare(required, Add(Whole(amps), slack)) <= 0
  {
    Compare(required, Add(Whole(amps), slack)) <= 0
  }

  /** The first rated cell meeting [required], or None when no rated cell meets it. */
  function FirstPassing(cells: seq<Cell>, required: Rational, slack: Rational, index: nat): (found: Optional<nat>)
    requires index <= |cells|
    requires slack.num >= 0
    decreases |cells| - index
    ensures found.Some? ==>
      found.value < |cells| && RatedCell(cells[found.value]) &&
      Meets(cells[found.value].amps, required, slack)
    ensures found.None? ==>
      forall i: nat | index <= i < |cells| ::
        !RatedCell(cells[i]) || !Meets(cells[i].amps, required, slack)
  {
    if index == |cells| then None
    else if RatedCell(cells[index]) &&
            Meets(cells[index].amps, required, slack) then
      Some(index)
    else
      FirstPassing(cells, required, slack, index + 1)
  }

  /**
   * One Table 8 row: the always-present columns and the optional solid values. Columns are
   * rationals so the printed decimals stay exact through the boundary.
   */
  datatype ResistanceRow = ResistanceRow(
    uncoated: Rational,
    coated: Rational,
    aluminum: Rational,
    uncoatedSolid: Optional<Rational>,
    coatedSolid: Optional<Rational>,
    aluminumSolid: Optional<Rational>
  )

  /** A solid-only row falls back to the stranded column, as Table 8 itself does. */
  function Fallback(primary: Optional<Rational>, stranded: Rational): (value: Optional<Rational>)
    ensures value.Some?
    ensures primary.Some? ==> value.value == primary.value
    ensures !primary.Some? ==> value.value == stranded
  {
    if primary.Some? then primary else Some(stranded)
  }

  /** The Table 8 value for [channel] and [stranding], falling back to the stranded value. */
  function ResistanceValue(row: ResistanceRow, channel: nat, solid: bool): (value: Optional<Rational>)
    requires channel < 3
    ensures value.Some?
    ensures if channel == 0 then
              if solid then value.value == FallbackValue(row.uncoatedSolid, row.uncoated).value
              else value.value == row.uncoated
          else if channel == 1 then
              if solid then value.value == FallbackValue(row.coatedSolid, row.coated).value
              else value.value == row.coated
          else
            if solid then value.value == FallbackValue(row.aluminumSolid, row.aluminum).value
            else value.value == row.aluminum
  {
    if channel == 0 then
      (if solid then Fallback(row.uncoatedSolid, row.uncoated) else Some(row.uncoated))
    else if channel == 1 then
      (if solid then Fallback(row.coatedSolid, row.coated) else Some(row.coated))
    else
      (if solid then Fallback(row.aluminumSolid, row.aluminum) else Some(row.aluminum))
  }

  /** [Fallback] as a value, so the postcondition of [ResistanceValue] names it. */
  function FallbackValue(primary: Optional<Rational>, stranded: Rational): (value: Optional<Rational>)
    ensures value.Some?
    ensures primary.Some? ==> value.value == primary.value
    ensures !primary.Some? ==> value.value == stranded
  {
    Fallback(primary, stranded)
  }

  /** True when the row lists a solid value for the [channel] the caller asked for. */
  function HasSolidOption(row: ResistanceRow, channel: nat): (has: bool)
    requires channel < 3
    ensures has == (if channel == 0 then row.uncoatedSolid.Some?
                    else if channel == 1 then row.coatedSolid.Some?
                    else row.aluminumSolid.Some?)
  {
    if channel == 0 then row.uncoatedSolid.Some?
    else if channel == 1 then row.coatedSolid.Some?
    else row.aluminumSolid.Some?
  }

  function Distance(a: nat, b: nat): (d: nat)
  {
    if a >= b then a - b else b - a
  }

  /**
   * True when [candidateKey] is nearer to [targetKey] than [bestKey], and larger on a tie. The
   * search carries keys as well as positions so the proof never needs to index a position that
   * has not been shown to be in range.
   */
  function PreferKeys(keys: seq<nat>, bestKey: nat, candidateKey: nat, targetKey: nat): (better: bool)
    requires bestKey < |keys| && candidateKey < |keys| && targetKey < |keys|
    ensures better <==>
      Distance(keys[bestKey], keys[targetKey]) > Distance(keys[candidateKey], keys[targetKey]) ||
      (Distance(keys[bestKey], keys[targetKey]) == Distance(keys[candidateKey], keys[targetKey]) &&
       keys[candidateKey] > keys[bestKey])
  {
    Distance(keys[bestKey], keys[targetKey]) > Distance(keys[candidateKey], keys[targetKey]) ||
    (Distance(keys[bestKey], keys[targetKey]) == Distance(keys[candidateKey], keys[targetKey]) &&
     keys[candidateKey] > keys[bestKey])
  }

  /**
   * Nearest available size index by circular-mil distance, larger size on a tie. The search
   * carries the current best position and the key it points at, so every comparison is on values
   * already shown to be inside [keys].
   */
  function NearestIndex(keys: seq<nat>, available: seq<nat>, target: nat, index: nat,
                        best: nat, bestKey: nat): (winner: nat)
    requires index <= |available| && best < |available|
    requires bestKey < |keys| && available[best] == bestKey
    requires target < |keys|
    requires forall i: nat | i < |available| :: available[i] < |keys|
    decreases |available| - index
    ensures winner < |available|
  {
    if index == |available| then best
    else
      var candidateKey := available[index];
      var prefer := PreferKeys(keys, bestKey, candidateKey, target);
      var next := if prefer then index else best;
      var nextKey := if prefer then candidateKey else bestKey;
      assert available[next] == nextKey;
      NearestIndex(keys, available, target, index + 1, next, nextKey)
  }

  /** [NearestIndex] for a nonempty list of available size indexes. */
  function Nearest(keys: seq<nat>, available: seq<nat>, target: nat): (winner: nat)
    requires |available| > 0
    requires target < |keys|
    requires forall i: nat | i < |available| :: available[i] < |keys|
    ensures winner < |available|
  {
    NearestIndex(keys, available, target, 1, 0, available[0])
  }
}
