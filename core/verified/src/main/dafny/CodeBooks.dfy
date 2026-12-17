/**
 * The code-edition decisions: which edition's data is used, which amendments apply, in what
 * order, and which amendment (if any) wins for each rule.
 *
 * The edition vocabulary, labels, citations, maps and the regional override interface stay in
 * Kotlin. This kernel takes their typed keys and the fields that make an amendment non-empty, and
 * returns one immutable resolution record. Every charge per rule keeps one provenance: 0 is the
 * base edition, 1 is the first applied amendment, and 2 is the second one when two are applied.
 */
module CodeBooks {
  datatype Optional<T> = None | Some(value: T)

  /**
   * What an amendment changes, by rule: whether it overrides the citation and whether it changes a
   * value, plus the other fields that make it non-empty in the Kotlin data model.
   */
  datatype Amendment = Amendment(
    ruleCount: nat,
    citationRules: seq<bool>,
    valueRules: seq<bool>,
    noteCount: nat,
    hasValuesOverride: bool,
    hasValuesTransform: bool,
    hasLoadTransform: bool
  )

  /** Both rule masks cover exactly the rules this resolution is about. */
  function WellFormedAmendment(a: Amendment): bool {
    |a.citationRules| == a.ruleCount && |a.valueRules| == a.ruleCount
  }

  /** True when this amendment touches [rule], by citation or by value. */
  function AmendmentCovers(a: Amendment, rule: nat): bool
    requires WellFormedAmendment(a) && rule < a.ruleCount
  {
    a.citationRules[rule] || a.valueRules[rule]
  }

  /**
   * The Kotlin data class treats an amendment with no citations, values, transforms or notes as
   * absent. The decision is made here, not by scanning the data model again in the caller.
   */
  function IsEmptyAmendment(a: Amendment): bool
    requires WellFormedAmendment(a)
  {
    a.noteCount == 0 && !a.hasValuesOverride && !a.hasValuesTransform && !a.hasLoadTransform &&
    (forall i: nat | i < a.ruleCount :: !AmendmentCovers(a, i))
  }

  /** A jurisdiction amendment keyed by the edition it amends. */
  datatype RegionalEntry = RegionalEntry(edition: nat, amendment: Amendment)

  /** The regional entries a map is allowed to hold: one well-formed amendment per edition. */
  function WellFormedEntries(entries: seq<RegionalEntry>, ruleCount: nat): bool {
    forall i: nat | i < |entries| ::
      WellFormedAmendment(entries[i].amendment) && entries[i].amendment.ruleCount == ruleCount
  }

  /** Edition keys are unique, so a selected edition has at most one row to apply. */
  ghost predicate UniqueEditions(entries: seq<RegionalEntry>) {
    forall i: nat, j: nat | 0 <= i < |entries| && i < j < |entries| ::
      entries[i].edition != entries[j].edition
  }

  /**
   * The first amendment for [edition] that has contents, or None. Without unique edition keys this
   * would be ambiguous, so the precondition is on the caller's map.
   */
  function FirstNonEmptyForEdition(entries: seq<RegionalEntry>, edition: nat, index: nat): (r: Optional<nat>)
    requires UniqueEditions(entries)
    requires forall i: nat | i < |entries| :: WellFormedAmendment(entries[i].amendment)
    requires index <= |entries|
    decreases |entries| - index
    ensures r.Some? ==> (r.value < |entries| &&
      entries[r.value].edition == edition && !IsEmptyAmendment(entries[r.value].amendment))
    ensures r.None? ==> (forall i: nat | i < |entries| && index <= i && entries[i].edition == edition ::
      IsEmptyAmendment(entries[i].amendment))
  {
    if index == |entries| then None
    else if entries[index].edition == edition && !IsEmptyAmendment(entries[index].amendment) then Some(index)
    else FirstNonEmptyForEdition(entries, edition, index + 1)
  }

  /** [FirstNonEmptyForEdition] from the start of the list. */
  function AmendmentFor(edition: nat, entries: seq<RegionalEntry>): (r: Optional<nat>)
    requires UniqueEditions(entries)
    requires forall i: nat | i < |entries| :: WellFormedAmendment(entries[i].amendment)
    ensures r.Some? ==> (r.value < |entries| &&
      entries[r.value].edition == edition && !IsEmptyAmendment(entries[r.value].amendment))
    ensures r.None? ==> (forall i: nat | i < |entries| && entries[i].edition == edition ::
      IsEmptyAmendment(entries[i].amendment))
  {
    FirstNonEmptyForEdition(entries, edition, 0)
  }

  /** A profile's selection input. Editions are the app's typed keys, in their enum order. */
  datatype Profile = Profile(
    selectedEdition: nat,
    selectedImplemented: bool,
    fallbackEdition: nat,
    regionEntries: seq<RegionalEntry>,
    custom: Optional<Amendment>,
    ruleCount: nat,
    regionIsNational: bool,
    regionIsCustom: bool
  )

  /** The selected data edition, with the code's explicit unsupported-edition fallback. */
  function SelectedDataEdition(selected: nat, implemented: bool, fallback: nat): (edition: nat)
    ensures implemented ==> edition == selected
    ensures !implemented ==> edition == fallback
  {
    if implemented then selected else fallback
  }

  /** True only when an unimplemented edition falls back to a different data edition. */
  function UsesFallbackEdition(selected: nat, implemented: bool, fallback: nat): (result: bool)
    ensures !implemented ==> result == (selected != fallback)
    ensures implemented ==> !result
  {
    !implemented && selected != fallback
  }

  /** True when this optional layer actually changes [rule] in this resolution. */
  function LayerAmends(a: Optional<Amendment>, rule: nat, ruleCount: nat): bool
    requires a.Some? ==> WellFormedAmendment(a.value)
  {
    a.Some? && rule < ruleCount && a.value.ruleCount == ruleCount && AmendmentCovers(a.value, rule)
  }

  /** The layer whose changes are shown for [rule]: the later layer wins. */
  function Winner(first: Optional<Amendment>, second: Optional<Amendment>, rule: nat, ruleCount: nat): (w: nat)
    requires rule < ruleCount
    requires first.Some? ==> WellFormedAmendment(first.value) && first.value.ruleCount == ruleCount
    requires second.Some? ==> WellFormedAmendment(second.value) && second.value.ruleCount == ruleCount
    ensures w == 0 || w == 1 || w == 2
    ensures LayerAmends(second, rule, ruleCount) ==> w == 2
    ensures !LayerAmends(second, rule, ruleCount) && LayerAmends(first, rule, ruleCount) ==> w == 1
    ensures !LayerAmends(second, rule, ruleCount) && !LayerAmends(first, rule, ruleCount) ==> w == 0
  {
    if LayerAmends(second, rule, ruleCount) then 2
    else if LayerAmends(first, rule, ruleCount) then 1
    else 0
  }

  /** One winner per rule, in rule order. Built by appending one rule's winner at a time. */
  function BuildWinners(ruleCount: nat, first: Optional<Amendment>, second: Optional<Amendment>,
                        rule: nat): (winners: seq<nat>)
    requires rule <= ruleCount
    requires first.Some? ==> WellFormedAmendment(first.value) && first.value.ruleCount == ruleCount
    requires second.Some? ==> WellFormedAmendment(second.value) && second.value.ruleCount == ruleCount
    decreases ruleCount - rule
    ensures |winners| == ruleCount - rule
    ensures forall i: nat | i < |winners| ::
      winners[i] == Winner(first, second, rule + i, ruleCount)
  {
    if rule == ruleCount then []
    else
      var w := Winner(first, second, rule, ruleCount);
      assert rule < ruleCount && w == Winner(first, second, rule, ruleCount);
      var rest := BuildWinners(ruleCount, first, second, rule + 1);
      var out := [w] + rest;
      out
  }

  /** The amendment the selected regional entry carries, or None when no row applies. */
  function SelectedRegionalAmendment(entries: seq<RegionalEntry>, ruleCount: nat,
                                     selected: Optional<nat>): (amendment: Optional<Amendment>)
    requires selected.Some? ==> selected.value < |entries|
    requires selected.Some? ==> WellFormedAmendment(entries[selected.value].amendment)
    ensures amendment.Some? ==> selected.Some? && amendment.value == entries[selected.value].amendment
    ensures amendment.None? ==> selected.None?
  {
    if selected.Some? then Some(entries[selected.value].amendment) else None
  }

  /** The custom layer only applies when it has contents. */
  function SelectedCustomAmendment(profile: Profile): (amendment: Optional<Amendment>)
    requires profile.custom.Some? ==> WellFormedAmendment(profile.custom.value)
  {
    if profile.custom.Some? && !IsEmptyAmendment(profile.custom.value) then profile.custom else None
  }

  /** The applied layers, in the order they are folded over the base edition. */
  datatype Layers = Layers(first: Optional<Amendment>, second: Optional<Amendment>)

  function AppliedLayers(profile: Profile): (layers: Layers)
    requires UniqueEditions(profile.regionEntries)
    requires WellFormedEntries(profile.regionEntries, profile.ruleCount)
    requires profile.custom.Some? ==>
      WellFormedAmendment(profile.custom.value) && profile.custom.value.ruleCount == profile.ruleCount
  {
    var regionLayer := SelectedRegionalAmendment(
      profile.regionEntries, profile.ruleCount, AmendmentFor(profile.selectedEdition, profile.regionEntries));
    var customLayer := SelectedCustomAmendment(profile);
    if regionLayer.Some? then Layers(regionLayer, customLayer)
    else if customLayer.Some? then Layers(customLayer, None)
    else Layers(None, None)
  }

  /** Counts the rules with a non-base winner. */
  function CountAmended(winners: seq<nat>, index: nat): (count: nat)
    requires index <= |winners|
    decreases |winners| - index
    ensures count <= |winners| - index
  {
    if index == |winners| then 0
    else (if winners[index] != 0 then 1 else 0) + CountAmended(winners, index + 1)
  }

  /** One resolution of a profile: data edition, applied layers, and per-rule provenance. */
  datatype Resolution = Resolution(
    selectedEdition: nat,
    dataEdition: nat,
    usesFallbackEdition: bool,
    regionalSelected: Optional<nat>,
    customApplied: bool,
    winners: seq<nat>,
    amendedRuleCount: nat,
    regionIsNational: bool,
    regionIsCustom: bool
  )

  /** Resolves [profile]. */
  function Resolve(profile: Profile): (r: Resolution)
    requires UniqueEditions(profile.regionEntries)
    requires WellFormedEntries(profile.regionEntries, profile.ruleCount)
    requires profile.custom.Some? ==>
      WellFormedAmendment(profile.custom.value) && profile.custom.value.ruleCount == profile.ruleCount
    ensures r.selectedEdition == profile.selectedEdition
    ensures r.dataEdition == SelectedDataEdition(
      profile.selectedEdition, profile.selectedImplemented, profile.fallbackEdition)
    ensures r.usesFallbackEdition == UsesFallbackEdition(
      profile.selectedEdition, profile.selectedImplemented, profile.fallbackEdition)
    ensures r.regionalSelected == AmendmentFor(profile.selectedEdition, profile.regionEntries)
    ensures r.customApplied == (profile.custom.Some? && !IsEmptyAmendment(profile.custom.value))
    ensures |r.winners| == profile.ruleCount
    ensures r.amendedRuleCount == CountAmended(r.winners, 0)
    ensures forall i: nat | i < |r.winners| :: (r.winners[i] ==
      Winner(AppliedLayers(profile).first, AppliedLayers(profile).second, i, profile.ruleCount))
    ensures r.regionIsNational == profile.regionIsNational
    ensures r.regionIsCustom == profile.regionIsCustom
  {
    var dataEdition := SelectedDataEdition(
      profile.selectedEdition, profile.selectedImplemented, profile.fallbackEdition);
    var usesFallback := UsesFallbackEdition(
      profile.selectedEdition, profile.selectedImplemented, profile.fallbackEdition);
    var regionalSelected := AmendmentFor(profile.selectedEdition, profile.regionEntries);
    var layers := AppliedLayers(profile);
    var winners := BuildWinners(profile.ruleCount, layers.first, layers.second, 0);
    var amended := CountAmended(winners, 0);
    Resolution(
      profile.selectedEdition, dataEdition, usesFallback, regionalSelected,
      profile.custom.Some? && !IsEmptyAmendment(profile.custom.value), winners, amended,
      profile.regionIsNational, profile.regionIsCustom
    )
  }
}