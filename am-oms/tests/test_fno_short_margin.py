from decimal import Decimal

import pytest

from am_oms.schemas import (
    InstrumentType,
    OptionLeg,
    OptionType,
    OrderCreateRequest,
    OrderSide,
    OrderType,
    Venue,
    WalletCreateRequest,
    WalletKind,
)
from am_oms.services import Oms, block_margin, calculate_short_margin, release_margin, reserve_margin
from tests.test_wallet_order import DB, Fake


def _opt(key="NSE_FO|NIFTY_CE", underlying="NIFTY 50", opt_type=OptionType.CE, lot_size=50):
    return OptionLeg(
        instrumentKey=key,
        underlying=underlying,
        expiry="2026-12-26",
        strike="25000",
        optionType=opt_type,
        lotSize=lot_size,
    )


def _req(w, **kw):
    base = dict(
        walletId=w.walletId,
        venue=Venue.PAPER,
        instrumentType=InstrumentType.OPTION,
        symbol="NIFTY50 26 DEC 25000 CE",
        side=OrderSide.BUY,
        orderType=OrderType.MARKET,
        quantity="50",
        option=_opt(),
    )
    base.update(kw)
    return OrderCreateRequest(**base)


def test_margin_ledger_helpers_preserve_invariant():
    cash = Decimal("100000.00")
    avail, reserved, blocked = cash, Decimal("0.00"), Decimal("0.00")
    avail, reserved = reserve_margin(avail, reserved, Decimal("10000.00"))
    assert avail == cash - reserved - blocked
    avail, blocked = block_margin(avail, blocked, Decimal("25000.00"))
    assert avail == cash - reserved - blocked
    avail, blocked = release_margin(avail, blocked, Decimal("15000.00"))
    assert avail == cash - reserved - blocked
    assert blocked == Decimal("10000.00")


@pytest.mark.asyncio
async def test_long_option_buy_sell_realizes_pnl():
    db, fake = DB(), Fake(ltp=Decimal("100.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="50000.00"))

    # Buy 50 @ 100 => debit 5000, available 45000
    buy, _ = await oms.create_order("u1", "tok", "long-buy", _req(w, side=OrderSide.BUY, quantity="50"))
    assert buy.status.value == "FILLED"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.available == "45000.00"
    assert w1.blockedMargin == "0.00"

    # Sell 50 @ 130 => credit 6500, realized P&L +1500, available 51500
    fake.ltp_v = Decimal("130.00")
    sell, _ = await oms.create_order("u1", "tok", "long-sell", _req(w, side=OrderSide.SELL, quantity="50"))
    assert sell.status.value == "FILLED"
    w2 = await oms.get_wallet("u1", w.walletId)
    assert w2.available == "51500.00"
    assert w2.blockedMargin == "0.00"
    pos = await db.positions.find_one({"walletId": w.walletId, "symbol": "NSE_FO|NIFTY_CE"})
    assert pos["qty"] == "0.00"
    assert pos["realizedPnl"] == "1500.00"


@pytest.mark.asyncio
async def test_short_option_sell_blocks_margin_and_cover_releases_with_pnl():
    db, fake = DB(), Fake(ltp=Decimal("200.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="10000.00"))

    # Index option margin: 200 * 100 * 12% = 2400.00
    expected_margin = calculate_short_margin(Decimal("200.00"), Decimal("100"), "NIFTY50", option=_opt())
    assert expected_margin == Decimal("2400.00")

    sell, _ = await oms.create_order("u1", "tok", "short-open", _req(w, side=OrderSide.SELL, quantity="100"))
    assert sell.status.value == "FILLED"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.blockedMargin == "2400.00"
    assert w1.available == "7600.00"
    pos1 = (await oms.list_positions("u1", w.walletId)).items[0]
    assert pos1.qty == "-100.00"
    assert pos1.avgPrice == "200.00"
    assert pos1.blockedMargin == "2400.00"

    # Buy back 100 @ 150 => release 2400 margin + realize (200 - 150) * 100 = +5000 profit
    fake.ltp_v = Decimal("150.00")
    cover, _ = await oms.create_order("u1", "tok", "short-cover", _req(w, side=OrderSide.BUY, quantity="100"))
    assert cover.status.value == "FILLED"
    w2 = await oms.get_wallet("u1", w.walletId)
    assert w2.blockedMargin == "0.00"
    assert w2.available == "15000.00"
    pos_doc = await db.positions.find_one({"walletId": w.walletId, "symbol": "NSE_FO|NIFTY_CE"})
    assert pos_doc["qty"] == "0.00"
    assert pos_doc["realizedPnl"] == "5000.00"


@pytest.mark.asyncio
async def test_short_option_insufficient_margin_rejected():
    db, fake = DB(), Fake(ltp=Decimal("200.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="1000.00"))

    # Stock option margin: 200 * 100 * 20% = 4000 > 1000 available
    stock_opt = _opt(key="NSE_FO|RELIANCE_CE", underlying="RELIANCE")
    sell, _ = await oms.create_order(
        "u1", "tok", "short-rej",
        _req(w, symbol="RELIANCE 26 DEC 3000 CE", option=stock_opt, side=OrderSide.SELL, quantity="100"),
    )
    assert sell.status.value == "REJECTED"
    assert sell.rejectReason == "INSUFFICIENT_MARGIN"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.available == "1000.00"
    assert w1.blockedMargin == "0.00"


@pytest.mark.asyncio
async def test_close_long_then_open_short_netting():
    db, fake = DB(), Fake(ltp=Decimal("100.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="20000.00"))

    # Open long 50 @ 100 => debit 5000, available 15000
    await oms.create_order("u1", "tok", "net-buy", _req(w, side=OrderSide.BUY, quantity="50"))

    # Sell 80 @ 120 => close 50 long (+1000 P&L, credit 6000 => 21000), open short 30 @ 120 (margin 30*120*12% = 432)
    fake.ltp_v = Decimal("120.00")
    sell, _ = await oms.create_order("u1", "tok", "net-sell", _req(w, side=OrderSide.SELL, quantity="80"))
    assert sell.status.value == "FILLED"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.blockedMargin == "432.00"
    assert w1.available == "20568.00"
    pos = (await oms.list_positions("u1", w.walletId)).items[0]
    assert pos.qty == "-30.00"
    assert pos.avgPrice == "120.00"
    assert pos.realizedPnl == "1000.00"


@pytest.mark.asyncio
async def test_buy_resting_stop_and_trail_check_cash():
    db, fake = DB(), Fake(ltp=Decimal("100.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="500.00"))

    stop_order, _ = await oms.create_order(
        "u1", "tok", "stop-buy-rej",
        _req(w, instrumentType=InstrumentType.EQUITY, option=None, symbol="RELIANCE",
             orderType=OrderType.STOP, triggerPrice="120.00", quantity="10"),
    )
    assert stop_order.status.value == "REJECTED"
    assert stop_order.rejectReason == "INSUFFICIENT_CASH"

    trail_order, _ = await oms.create_order(
        "u1", "tok", "trail-buy-rej",
        _req(w, instrumentType=InstrumentType.EQUITY, option=None, symbol="RELIANCE",
             orderType=OrderType.TRAIL, trailJump="5.00", quantity="10"),
    )
    assert trail_order.status.value == "REJECTED"
    assert trail_order.rejectReason == "INSUFFICIENT_CASH"


@pytest.mark.asyncio
async def test_short_super_oco_exit_uses_instrument_key_and_no_phantom_cash():
    from am_oms.matcher import match_once

    db, fake = DB(), Fake(ltp=Decimal("200.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="10000.00"))

    # Short SUPER option @ 200, qty 50 => margin 200*50*12% = 1200, avail 8800, reserved 0
    o, _ = await oms.create_order(
        "u1", "tok", "super-short",
        _req(w, side=OrderSide.SELL, orderType=OrderType.SUPER, quantity="50", targetPrice="150.00", stopLoss="250.00"),
    )
    assert o.status.value == "FILLED"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.available == "8800.00"
    assert w1.reserved == "0.00"
    assert w1.blockedMargin == "1200.00"

    # Drop LTP to 140 => match_once must look up by instrumentKey and fill the BUY LIMIT target exit
    fake.ltp_v = Decimal("140.00")
    filled = await match_once(oms)
    assert filled == 1
    w2 = await oms.get_wallet("u1", w.walletId)
    # Profit = (200 - 140) * 50 = +3000; released margin = 1200; reserved must stay 0 (never negative)
    assert w2.reserved == "0.00"
    assert w2.blockedMargin == "0.00"
    assert w2.available == "13000.00"


@pytest.mark.asyncio
async def test_resting_short_reserves_margin_and_closing_buy_not_blocked():
    db, fake = DB(), Fake(ltp=Decimal("100.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="2000.00"))

    # Resting SELL LIMIT F&O @ 200 qty 50 => margin 200*50*12% = 1200 <= 2000 (accepted & reserved)
    sell_lim, _ = await oms.create_order(
        "u1", "tok", "rest-short-lim",
        _req(w, side=OrderSide.SELL, orderType=OrderType.LIMIT, limitPrice="200.00", quantity="50"),
    )
    assert sell_lim.status.value == "ACCEPTED"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.reserved == "1200.00"
    assert w1.available == "800.00"

    # Cancel releases the reserved margin cleanly back to 2000
    await oms.cancel_order("u1", sell_lim.orderId)
    w2 = await oms.get_wallet("u1", w.walletId)
    assert w2.reserved == "0.00"
    assert w2.available == "2000.00"

    # Open a real short @ 100 qty 50 (margin 600, avail 1400)
    await oms.create_order("u1", "tok", "open-short", _req(w, side=OrderSide.SELL, quantity="50"))
    # Closing BUY LIMIT @ 90 qty 50 needs 4500 notional > 1400 avail, but must NOT be blocked
    close_lim, _ = await oms.create_order(
        "u1", "tok", "close-short-lim",
        _req(w, side=OrderSide.BUY, orderType=OrderType.LIMIT, limitPrice="90.00", quantity="50"),
    )
    assert close_lim.status.value == "ACCEPTED"
    w3 = await oms.get_wallet("u1", w.walletId)
    assert w3.reserved == "0.00"
    assert w3.available == "1400.00"


@pytest.mark.asyncio
async def test_losing_short_cover_floors_wallet_available_at_zero():
    db, fake = DB(), Fake(ltp=Decimal("100.00"))
    oms = Oms(db, fake)
    w, _ = await oms.create_wallet("u1", "tok", WalletCreateRequest(kind=WalletKind.PAPER, seedAmount="2000.00"))

    # Short 50 @ 100 => margin 600, avail 1400
    await oms.create_order("u1", "tok", "gap-short", _req(w, side=OrderSide.SELL, quantity="50"))
    # Gap up to 200 => loss = -5000 > (1400 + 600) => available must floor at 0.00
    fake.ltp_v = Decimal("200.00")
    cover, _ = await oms.create_order("u1", "tok", "gap-cover", _req(w, side=OrderSide.BUY, quantity="50"))
    assert cover.status.value == "FILLED"
    w1 = await oms.get_wallet("u1", w.walletId)
    assert w1.available == "0.00"
    assert w1.blockedMargin == "0.00"
