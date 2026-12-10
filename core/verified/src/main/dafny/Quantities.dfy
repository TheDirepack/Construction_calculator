include "Roots.dfy"

module Quantities {
  import opened Rationals
  import opened Roots

  type Power = p: int | 0 <= p <= 3 witness 0

  datatype Measurement = Measurement(amount: Rational, power: Power)
  datatype Operation = Plus | Minus | Times | Over

  datatype Error =
    EntrySyntax | Incomplete | DivideByZero | NegativeRoot | BeyondCubic |
    CannotCombine(left: Power, right: Power) | CannotDivide(left: Power, right: Power) |
    CannotSquare(power: Power) | CannotRoot(power: Power) | InvalidLiteral(index: nat)

  datatype Outcome = Success(value: Measurement) | Failure(error: Error)

  ghost predicate CanCombine(a: Power, b: Power) {
    a == b || (a <= 1 && b <= 1)
  }

  function Apply(op: Operation, a: Measurement, b: Measurement): (r: Outcome)
    ensures op.Plus? || op.Minus? ==>
      if CanCombine(a.power, b.power) then
        r.Success? && r.value.power == (if a.power >= b.power then a.power else b.power) &&
        r.value.amount.Value() == (if op.Plus? then a.amount.Value() + b.amount.Value()
                                  else a.amount.Value() - b.amount.Value())
      else r == Failure(CannotCombine(a.power, b.power))
    ensures op.Times? ==>
      if a.power + b.power <= 3 then
        r.Success? && r.value.power == a.power + b.power &&
        r.value.amount.Value() == a.amount.Value() * b.amount.Value()
      else r == Failure(BeyondCubic)
    ensures op.Over? ==>
      if b.amount.num == 0 then r == Failure(DivideByZero)
      else if a.power < b.power then r == Failure(CannotDivide(a.power, b.power))
      else r.Success? && r.value.power == a.power - b.power &&
           b.amount.Value() != 0.0 && r.value.amount.Value() == a.amount.Value() / b.amount.Value()
  {
    match op
    case Plus | Minus =>
      if a.power == b.power || (a.power <= 1 && b.power <= 1) then
        var p := if a.power >= b.power then a.power else b.power;
        Success(Measurement(if op.Plus? then Add(a.amount, b.amount) else Sub(a.amount, b.amount), p))
      else Failure(CannotCombine(a.power, b.power))
    case Times =>
      var p := a.power + b.power;
      if p > 3 then Failure(BeyondCubic) else Success(Measurement(Mul(a.amount, b.amount), p))
    case Over =>
      if b.amount.num == 0 then Failure(DivideByZero)
      else if a.power < b.power then Failure(CannotDivide(a.power, b.power))
      else Success(Measurement(Div(a.amount, b.amount), a.power - b.power))
  }

  function Square(a: Measurement): (r: Outcome)
    ensures if 2 * a.power > 3 then r == Failure(CannotSquare(a.power))
      else r.Success? && r.value.power == 2 * a.power &&
           r.value.amount.Value() == a.amount.Value() * a.amount.Value()
  {
    var p := 2 * a.power;
    if p > 3 then Failure(CannotSquare(a.power))
    else Success(Measurement(Mul(a.amount, a.amount), p))
  }

  function Root(a: Measurement): (r: Outcome)
    ensures if a.amount.num < 0 then r == Failure(NegativeRoot)
      else if a.power % 2 != 0 then r == Failure(CannotRoot(a.power))
      else r.Success? && 2 * r.value.power == a.power && WithinRootBound(a.amount.Value(), r.value.amount.Value())
  {
    if a.amount.num < 0 then Failure(NegativeRoot)
    else if a.power % 2 != 0 then Failure(CannotRoot(a.power))
    else Success(Measurement(Sqrt(a.amount), a.power / 2))
  }
}
