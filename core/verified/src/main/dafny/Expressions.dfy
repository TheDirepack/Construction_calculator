include "Quantities.dfy"

module Expressions {
  import opened Quantities
  import opened Rationals

  datatype Token = Operand(outcome: Outcome) | Binary(op: Operation) | Open | Close | Sqrt | Squared
  datatype Parsed = Parsed(outcome: Outcome, end: nat)

  function Precedence(op: Operation): (level: nat)
    ensures 1 <= level <= 2
  {
    if op.Plus? || op.Minus? then 1 else 2
  }

  function IsBinary(tokens: seq<Token>, i: nat, level: nat): bool
  {
    i < |tokens| && tokens[i].Binary? && Precedence(tokens[i].op) == level
  }

  function Evaluate(tokens: seq<Token>): (r: Outcome)
    ensures |tokens| == 0 ==> r == Failure(Incomplete)
  {
    var result := Parse(tokens, 0, 1);
    if result.outcome.Success? && result.end != |tokens| then Failure(EntrySyntax)
    else result.outcome
  }

  // Levels from outermost to innermost: addition, multiplication, prefix, postfix, primary.
  function Parse(tokens: seq<Token>, start: nat, level: nat): (r: Parsed)
    requires start <= |tokens| && 1 <= level <= 5
    ensures start <= r.end <= |tokens|
    ensures start == |tokens| ==> r.outcome == Failure(Incomplete)
    ensures r.outcome.Success? ==> start < r.end
    ensures r.outcome.Success? && level <= 2 ==> !IsBinary(tokens, r.end, 2)
    ensures r.outcome.Success? && level == 1 ==> !IsBinary(tokens, r.end, 1)
    ensures r.outcome.Success? && 3 <= level <= 4 ==> !HasSquare(tokens, r.end)
    decreases |tokens| - start, 6 - level, 1
  {
    if level <= 2 then
      var first := Parse(tokens, start, level + 1);
      if first.outcome.Failure? then first else Infix(tokens, first.end, level, first.outcome.value)
    else if start == |tokens| then Parsed(Failure(Incomplete), start)
    else if level == 3 then
      var token := tokens[start];
      if token.Sqrt? || (token.Binary? && token.op.Minus?) then
        var arg := Parse(tokens, start + 1, 3);
        if arg.outcome.Failure? then arg
        else
          var q := arg.outcome.value;
          Parsed(if token.Sqrt? then Root(q) else Success(Measurement(Neg(q.amount), q.power)), arg.end)
      else Parse(tokens, start, 4)
    else if level == 4 then
      var first := Parse(tokens, start, 5);
      if first.outcome.Failure? then first else Postfix(tokens, first.end, first.outcome.value)
    else
      match tokens[start]
      case Operand(outcome) => Parsed(outcome, start + 1)
      case Open =>
        var inner := Parse(tokens, start + 1, 1);
        if inner.outcome.Failure? then inner
        else if inner.end == |tokens| then Parsed(Failure(Incomplete), inner.end)
        else if !tokens[inner.end].Close? then Parsed(Failure(EntrySyntax), inner.end)
        else Parsed(inner.outcome, inner.end + 1)
      case _ => Parsed(Failure(EntrySyntax), start)
  }

  // Left folds at each infix level. A right operand consumes every tighter operator before this
  // level applies, preserving both left associativity and the order of arithmetic errors.
  function Infix(tokens: seq<Token>, start: nat, level: nat, left: Measurement): (r: Parsed)
    requires start <= |tokens| && 1 <= level <= 2
    ensures start <= r.end <= |tokens|
    requires level == 1 ==> !IsBinary(tokens, start, 2)
    ensures r.outcome.Success? ==> !IsBinary(tokens, r.end, 2)
    ensures r.outcome.Success? && level == 1 ==> !IsBinary(tokens, r.end, 1)
    ensures !IsBinary(tokens, start, level) ==> r == Parsed(Success(left), start)
    decreases |tokens| - start, 6 - level, 0
  {
    if !IsBinary(tokens, start, level) then Parsed(Success(left), start)
    else
      var next := Parse(tokens, start + 1, level + 1);
      if next.outcome.Failure? then next
      else
        var combined := Apply(tokens[start].op, left, next.outcome.value);
        if combined.Failure? then Parsed(combined, next.end)
        else Infix(tokens, next.end, level, combined.value)
  }

  function HasSquare(tokens: seq<Token>, i: nat): bool {
    i < |tokens| && tokens[i].Squared?
  }

  function Postfix(tokens: seq<Token>, start: nat, value: Measurement): (r: Parsed)
    requires start <= |tokens|
    ensures start <= r.end <= |tokens|
    ensures r.outcome.Success? ==> !HasSquare(tokens, r.end)
    ensures !HasSquare(tokens, start) ==> r == Parsed(Success(value), start)
    decreases |tokens| - start, 0, 0
  {
    if !HasSquare(tokens, start) then Parsed(Success(value), start)
    else
      var square := Square(value);
      if square.Failure? then Parsed(square, start + 1)
      else Postfix(tokens, start + 1, square.value)
  }
}
