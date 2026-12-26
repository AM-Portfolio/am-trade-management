from decimal import Decimal
from typing import Any

import pytest

from am_oms.risk import intrinsic_value, run_risk_liquidation_pass, settle_expired_options


class _Col:
    def __init__(self):
        self.docs: list[dict[str, Any]] = []

    def _match(self, doc: dict[str, Any], flt: dict[str, Any]) -> bool:
        for k, v in flt.items():
            if isinstance(v, dict) and "$exists" in v:
                exists = k in doc and doc[k] is not None
                if bool(v["$exists"]) != exists:
                    return False
            elif doc.get(k) != v:
                return False
        return True

    async def insert_one(self, doc: dict[str, Any]):
        self.docs.append(dict(doc))

    async def find_one(self, flt: dict[str, Any]):
        for d in self.docs:
            if self._match(d, flt):
                return dict(d)
        return None

    async def find(self, flt: dict[str, Any]):
        for d in list(self.docs):
            if self._match(d, flt):
                yield dict(d)

    async def update_one(self, flt: dict[str, Any], upd: dict[str, Any]):
        for d in self.docs:
            if self._match(d, flt):
                if "$set" in upd:
                    d.update(upd["$set"])
                return

    async def find_one_and_update(self, flt: dict[str, Any], upd: dict[str, Any], return_document=None):
        for d in self.docs:
            if self._match(d, flt):
                if "$set" in upd:
                    d.update(upd["$set"])
                return dict(d)
        return None


class _DB:
    def __init__(self):
        self.wallets = _Col()
        self.positions = _Col()
        self.audit_events = _Col()


def _seed_wallet(db: _DB, wid: str, available: str, blocked: str = "0.00"):
    db.wallets.docs.append({
        "walletId": wid,
        "kind": "PAPER",
        "available": available,
        "reserved": "0.00",
        "blockedMargin": blocked,
    })


def _seed_pos(
    db: _DB,
    wid: str,
    symbol: str,
    qty: str,
    avg: str,
    blocked: str = "0.00",
    *,
    inst: str = "OPTION",
    underlying: str = "NIFTY",
    expiry: str = "2026-12-26",
    strike: str = "25000",
    opt_type: str = "CE",
):
    db.positions.docs.append({
        "walletId": wid,
        "symbol": symbol,
        "instrumentType": inst,
        "qty": qty,
        "avgPrice": avg,
        "blockedMargin": blocked,
        "realizedPnl": "0.00",
        "option": {
            "underlying": underlying,
            "expiry": expiry,
            "strike": strike,
            "optionType": opt_type,
        },
    })


@pytest.mark.asyncio
async def test_market_closed_skips_liquidation():
    db = _DB()
    _seed_wallet(db, "w1", "1000.00", "9000.00")
    _seed_pos(db, "w1", "NIFTY_CE", "-50.00", "100.00", "9000.00")
    res = await run_risk_liquidation_pass(db, ltp_map={"NIFTY_CE": Decimal("500.00")}, is_market_open=False)
    assert res["skipped"] is True
    assert res["reason"] == "MARKET_CLOSED"
    assert res["liquidations"] == []


@pytest.mark.asyncio
async def test_margin_warning_and_stale_ltp_skip():
    db = _DB()
    _seed_wallet(db, "w1", "1000.00", "9000.00")  # 90% utilized
    _seed_pos(db, "w1", "LIVE_CE", "-50.00", "100.00", "9000.00")
    _seed_pos(db, "w1", "STALE_CE", "-50.00", "100.00", "0.00")
    res = await run_risk_liquidation_pass(
        db,
        ltp_map={"LIVE_CE": Decimal("105.00"), "STALE_CE": Decimal("0.00")},
        is_market_open=True,
    )
    assert len(res["warnings"]) == 1
    assert res["warnings"][0]["walletId"] == "w1"
    assert len(res["skippedStale"]) == 1
    assert res["skippedStale"][0]["symbol"] == "STALE_CE"
    assert res["liquidations"] == []


@pytest.mark.asyncio
async def test_worst_loss_first_liquidation_and_wallet_deficit_floor():
    db = _DB()
    _seed_wallet(db, "w1", "1000.00", "4000.00")
    _seed_pos(db, "w1", "SMALL_LOSS", "-10.00", "100.00", "2000.00")  # loss -500
    _seed_pos(db, "w1", "BIG_LOSS", "-10.00", "100.00", "2000.00")    # loss -8000 (gap)
    res = await run_risk_liquidation_pass(
        db,
        ltp_map={"SMALL_LOSS": Decimal("150.00"), "BIG_LOSS": Decimal("900.00")},
        is_market_open=True,
    )
    # BIG_LOSS must be liquidated first
    assert res["liquidations"][0]["symbol"] == "BIG_LOSS"
    # Cash floor >= 0 and deficit logged
    w1 = await db.wallets.find_one({"walletId": "w1"})
    assert Decimal(w1["available"]) == Decimal("0.00")
    assert len(res["deficits"]) >= 1
    assert len(db.audit_events.docs) >= 1


@pytest.mark.asyncio
async def test_multi_user_wallet_isolation_on_liquidation():
    db = _DB()
    _seed_wallet(db, "w_risk", "0.00", "1000.00")
    _seed_pos(db, "w_risk", "SHARED_OPT", "-50.00", "100.00", "1000.00")
    _seed_wallet(db, "w_safe", "50000.00", "1000.00")
    _seed_pos(db, "w_safe", "SHARED_OPT", "-50.00", "100.00", "1000.00")

    res = await run_risk_liquidation_pass(
        db,
        ltp_map={"SHARED_OPT": Decimal("150.00")},
        is_market_open=True,
    )
    assert len(res["liquidations"]) == 1
    assert res["liquidations"][0]["walletId"] == "w_risk"
    safe_pos = await db.positions.find_one({"walletId": "w_safe", "symbol": "SHARED_OPT"})
    assert safe_pos["qty"] == "-50.00"


@pytest.mark.asyncio
async def test_double_close_guard_does_not_liquidate_already_closed():
    db = _DB()
    _seed_wallet(db, "w1", "1000.00", "2000.00")
    _seed_pos(db, "w1", "OPT_1", "0.00", "100.00", "0.00")
    res = await run_risk_liquidation_pass(db, ltp_map={"OPT_1": Decimal("500.00")}, is_market_open=True)
    assert res["liquidations"] == []


@pytest.mark.asyncio
async def test_expiry_settlement_itm_otm_and_idempotency():
    assert intrinsic_value("CE", Decimal("25200"), Decimal("25000")) == Decimal("200.00")
    assert intrinsic_value("PE", Decimal("25200"), Decimal("25000")) == Decimal("0.00")

    db = _DB()
    _seed_wallet(db, "w1", "10000.00", "5000.00")
    _seed_pos(db, "w1", "LONG_ITM_CE", "10.00", "50.00", "0.00", strike="25000", opt_type="CE")
    _seed_pos(db, "w1", "SHORT_OTM_PE", "-10.00", "40.00", "5000.00", strike="25000", opt_type="PE")

    first = await settle_expired_options(
        db,
        expiry_date="2026-12-26",
        spot_by_underlying={"NIFTY": Decimal("25100.00")},
    )
    assert len(first["settled"]) == 2
    # Long ITM credited +1000, Short OTM margin 5000 released + entry premium 400 credited => 10000 + 1000 + 5000 + 400 = 16400
    w1 = await db.wallets.find_one({"walletId": "w1"})
    assert w1["available"] == "16400.00"
    assert w1["blockedMargin"] == "0.00"
    short_pos = await db.positions.find_one({"walletId": "w1", "symbol": "SHORT_OTM_PE"})
    assert short_pos["realizedPnl"] == "400.00"

    # Second run must be a no-op due to settledExpiryAt idempotency marker
    second = await settle_expired_options(
        db,
        expiry_date="2026-12-26",
        spot_by_underlying={"NIFTY": Decimal("25100.00")},
    )
    assert second["settled"] == []


@pytest.mark.asyncio
async def test_short_itm_expiry_realizes_pnl_and_audits_deficit():
    db = _DB()
    _seed_wallet(db, "w1", "100.00", "500.00")
    # Short 10 CE @ avg 40, strike 25000, spot 25200 => iv=200, cashDelta=(40-200)*10 = -1600
    # raw_avail = 100 + 500 - 1600 = -1000 => floored to 0, deficit 1000 audited
    _seed_pos(db, "w1", "SHORT_ITM_CE", "-10.00", "40.00", "500.00", strike="25000", opt_type="CE")
    res = await settle_expired_options(
        db,
        expiry_date="2026-12-26",
        spot_by_underlying={"NIFTY": Decimal("25200.00")},
    )
    assert len(res["settled"]) == 1
    assert res["settled"][0]["realizedPnl"] == "-1600.00"
    assert res["settled"][0]["deficit"] == "1000.00"
    w1 = await db.wallets.find_one({"walletId": "w1"})
    assert w1["available"] == "0.00"
    assert any(e["type"] == "expiryDeficit" for e in db.audit_events.docs)


@pytest.mark.asyncio
async def test_liquidation_continues_when_remaining_short_still_under_margined():
    db = _DB()
    # cash = 5000 (avail 1000 + blocked 4000).
    # POS_A loss = -3000, POS_B loss = -2500 => total unrealized = -5500, net_equity = -500 (breach).
    # After liquidating POS_A, cash = 2000, remaining unrealized = -2500, net_equity = -500 (STILL breach!).
    _seed_wallet(db, "w1", "1000.00", "4000.00")
    _seed_pos(db, "w1", "POS_A", "-10.00", "100.00", "2000.00")
    _seed_pos(db, "w1", "POS_B", "-10.00", "100.00", "2000.00")
    res = await run_risk_liquidation_pass(
        db,
        ltp_map={"POS_A": Decimal("400.00"), "POS_B": Decimal("350.00")},
        is_market_open=True,
    )
    syms = [x["symbol"] for x in res["liquidations"]]
    assert syms == ["POS_A", "POS_B"]
