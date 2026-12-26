from __future__ import annotations

from datetime import datetime, time, timedelta, timezone
from decimal import Decimal
from typing import Any

from pymongo import ReturnDocument

from am_oms.schemas import money, now

_IST = timezone(timedelta(hours=5, minutes=30))
_MARKET_OPEN = time(9, 15)
_MARKET_CLOSE = time(15, 30)
_FNO_TYPES = ("OPTION", "FUTURE")
_ZERO = Decimal("0.00")


def is_market_hours_ist(at: datetime | None = None) -> bool:
    """Return True only during Mon-Fri 09:15-15:30 IST."""
    dt = (at or datetime.now(timezone.utc)).astimezone(_IST)
    if dt.weekday() >= 5:
        return False
    t = dt.time()
    return _MARKET_OPEN <= t <= _MARKET_CLOSE


def _dec(val: Any) -> Decimal:
    return Decimal(str(val or "0.00"))


def intrinsic_value(option_type: str, spot: Decimal, strike: Decimal) -> Decimal:
    """Option intrinsic value at expiry: CE=max(0, spot-strike), PE=max(0, strike-spot)."""
    ot = str(option_type or "").strip().upper()
    if ot == "CE":
        return max(_ZERO, spot - strike).quantize(Decimal("0.01"))
    if ot == "PE":
        return max(_ZERO, strike - spot).quantize(Decimal("0.01"))
    return _ZERO


async def run_risk_liquidation_pass(
    db: Any,
    *,
    ltp_map: dict[str, Decimal],
    is_market_open: bool | None = None,
    warning_ratio: Decimal = Decimal("0.80"),
    maintenance_ratio: Decimal = Decimal("0.50"),
    at: datetime | None = None,
) -> dict[str, Any]:
    """Check open short F&O positions per wallet and liquidate worst-loss-first if breached."""
    open_flag = is_market_hours_ist(at) if is_market_open is None else is_market_open
    if not open_flag:
        return {
            "skipped": True,
            "reason": "MARKET_CLOSED",
            "warnings": [],
            "liquidations": [],
            "deficits": [],
            "skippedStale": [],
        }

    warnings: list[dict[str, Any]] = []
    liquidations: list[dict[str, Any]] = []
    deficits: list[dict[str, Any]] = []
    skipped_stale: list[dict[str, Any]] = []
    ts = now()

    async for wallet in db.wallets.find({"kind": "PAPER"}):
        wid = wallet["walletId"]
        avail = _dec(wallet.get("available"))
        reserved = _dec(wallet.get("reserved"))
        blocked = _dec(wallet.get("blockedMargin"))
        cash = avail + reserved + blocked

        shorts: list[tuple[Decimal, dict[str, Any], Decimal, Decimal, Decimal]] = []
        async for pos in db.positions.find({"walletId": wid}):
            if pos.get("instrumentType") not in _FNO_TYPES:
                continue
            qty = _dec(pos.get("qty"))
            if qty >= 0:
                continue
            sym = pos["symbol"]
            ltp = _dec(ltp_map.get(sym, _ZERO))
            if ltp <= 0:
                skipped_stale.append({"walletId": wid, "symbol": sym})
                continue
            avg_px = _dec(pos.get("avgPrice"))
            pnl = (avg_px - ltp) * abs(qty)
            shorts.append((pnl, pos, qty, avg_px, ltp))

        if not shorts:
            continue

        unrealized_pnl = sum((item[0] for item in shorts), _ZERO)
        net_equity = cash + unrealized_pnl
        maintenance_margin = (blocked * maintenance_ratio).quantize(Decimal("0.01"))

        if cash > 0 and (blocked / cash) >= warning_ratio:
            warnings.append({
                "walletId": wid,
                "utilization": str((blocked / cash).quantize(Decimal("0.01"))),
                "netEquity": money(net_equity),
            })

        if net_equity > maintenance_margin and net_equity > _ZERO:
            continue

        # Liquidate worst-loss-first (most negative unrealized P&L first).
        shorts.sort(key=lambda item: item[0])
        remaining_unrealized = unrealized_pnl
        for pnl, pos, qty, avg_px, ltp in shorts:
            if net_equity > maintenance_margin and net_equity > _ZERO:
                break
            sym = pos["symbol"]
            # Atomic qty < 0 guard scoped strictly by walletId to prevent double-close.
            closed = await db.positions.find_one_and_update(
                {"walletId": wid, "symbol": sym, "qty": pos["qty"]},
                {
                    "$set": {
                        "qty": money(_ZERO),
                        "blockedMargin": money(_ZERO),
                        "realizedPnl": money(_dec(pos.get("realizedPnl")) + pnl),
                        "liquidatedAt": ts,
                        "updatedAt": ts,
                    }
                },
                return_document=ReturnDocument.AFTER,
            )
            if not closed:
                continue

            pos_blocked = min(_dec(pos.get("blockedMargin")), blocked)
            new_blocked = max(_ZERO, blocked - pos_blocked)
            raw_avail = avail + pos_blocked + pnl
            deficit = _ZERO
            if raw_avail < _ZERO:
                deficit = abs(raw_avail)
                new_avail = _ZERO
                deficits.append({
                    "walletId": wid,
                    "symbol": sym,
                    "liquidationDeficit": money(deficit),
                    "timestamp": ts,
                })
                await db.audit_events.insert_one({
                    "type": "liquidationDeficit",
                    "walletId": wid,
                    "symbol": sym,
                    "deficit": money(deficit),
                    "ltp": money(ltp),
                    "createdAt": ts,
                })
            else:
                new_avail = raw_avail

            await db.wallets.update_one(
                {"walletId": wid},
                {"$set": {"available": money(new_avail), "blockedMargin": money(new_blocked), "updatedAt": ts}},
            )
            avail = new_avail
            blocked = new_blocked
            cash = avail + reserved + blocked
            maintenance_margin = (blocked * maintenance_ratio).quantize(Decimal("0.01"))
            # Recompute net equity including unrealized P&L of all remaining open shorts.
            remaining_unrealized -= pnl
            net_equity = cash + remaining_unrealized

            liquidations.append({
                "walletId": wid,
                "symbol": sym,
                "coveredQty": money(abs(qty)),
                "exitPrice": money(ltp),
                "realizedPnl": money(pnl),
                "releasedMargin": money(pos_blocked),
                "liquidationDeficit": money(deficit),
            })

    return {
        "skipped": False,
        "warnings": warnings,
        "liquidations": liquidations,
        "deficits": deficits,
        "skippedStale": skipped_stale,
    }


async def settle_expired_options(
    db: Any,
    *,
    expiry_date: str,
    spot_by_underlying: dict[str, Decimal],
    at: datetime | None = None,
) -> dict[str, Any]:
    """Settle expired OPTION positions at intrinsic value with idempotency marker."""
    ts = (at or datetime.now(timezone.utc)).isoformat()
    settled: list[dict[str, Any]] = []
    skipped: list[dict[str, Any]] = []

    async for pos in db.positions.find({"instrumentType": "OPTION"}):
        if pos.get("settledExpiryAt"):
            continue
        opt = pos.get("option") or {}
        if str(opt.get("expiry") or "") != expiry_date:
            continue
        qty = _dec(pos.get("qty"))
        if qty == _ZERO:
            continue
        wid = pos["walletId"]
        sym = pos["symbol"]
        underlying = str(opt.get("underlying") or "").strip().upper()
        spot = _dec(spot_by_underlying.get(underlying, _ZERO))
        if spot <= _ZERO:
            skipped.append({"walletId": wid, "symbol": sym, "reason": "MISSING_SPOT"})
            continue

        strike = _dec(opt.get("strike"))
        opt_type = str(opt.get("optionType") or "")
        iv = intrinsic_value(opt_type, spot, strike)

        # Idempotent atomic claim strictly scoped by walletId.
        claimed = await db.positions.find_one_and_update(
            {"walletId": wid, "symbol": sym, "settledExpiryAt": {"$exists": False}},
            {
                "$set": {
                    "qty": money(_ZERO),
                    "blockedMargin": money(_ZERO),
                    "settledExpiryAt": ts,
                    "updatedAt": ts,
                }
            },
            return_document=ReturnDocument.AFTER,
        )
        if not claimed:
            continue

        wallet = await db.wallets.find_one({"walletId": wid})
        if not wallet:
            continue
        avail = _dec(wallet.get("available"))
        blocked = _dec(wallet.get("blockedMargin"))
        avg_px = _dec(pos.get("avgPrice"))
        pos_blocked = min(_dec(pos.get("blockedMargin")), blocked)

        cash_delta = _ZERO
        realized_delta = _ZERO
        deficit = _ZERO
        if qty > _ZERO:
            # Long OTM: delta 0; Long ITM: credit intrinsic * qty
            cash_delta = iv * qty
            realized_delta = (iv - avg_px) * qty
            new_avail = avail + cash_delta
            new_blocked = blocked
        else:
            # Short option entry premium is realized at expiry: OTM credits avgPrice * abs(qty),
            # ITM settles (avgPrice - iv) * abs(qty).
            cash_delta = (avg_px - iv) * abs(qty)
            realized_delta = cash_delta
            raw_avail = avail + pos_blocked + cash_delta
            if raw_avail < _ZERO:
                deficit = abs(raw_avail)
                new_avail = _ZERO
                await db.audit_events.insert_one({
                    "type": "expiryDeficit",
                    "walletId": wid,
                    "symbol": sym,
                    "deficit": money(deficit),
                    "intrinsic": money(iv),
                    "createdAt": ts,
                })
            else:
                new_avail = raw_avail
            new_blocked = max(_ZERO, blocked - pos_blocked)

        await db.positions.update_one(
            {"walletId": wid, "symbol": sym},
            {"$set": {"realizedPnl": money(_dec(pos.get("realizedPnl")) + realized_delta), "updatedAt": ts}},
        )
        await db.wallets.update_one(
            {"walletId": wid},
            {"$set": {"available": money(new_avail), "blockedMargin": money(new_blocked), "updatedAt": ts}},
        )
        settled.append({
            "walletId": wid,
            "symbol": sym,
            "qty": money(qty),
            "intrinsic": money(iv),
            "cashDelta": money(cash_delta),
            "realizedPnl": money(realized_delta),
            "releasedMargin": money(pos_blocked if qty < _ZERO else _ZERO),
            "deficit": money(deficit),
            "settledExpiryAt": ts,
        })

    return {"settled": settled, "skipped": skipped}
