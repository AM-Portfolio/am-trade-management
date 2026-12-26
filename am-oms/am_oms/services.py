from __future__ import annotations
from decimal import Decimal
from typing import Any
import httpx
from pymongo import ReturnDocument
from am_platform_common import APIException, BadRequestError, NotFoundError
from am_oms.clients import Clients
from am_oms.core.config import get_settings
from am_oms.matcher import limit_touchable, stop_touchable
from am_oms.paper_execution import PaperExecutionEngine
from am_oms.risk import (
    intrinsic_value,
    is_market_hours_ist,
    run_risk_liquidation_pass,
    settle_expired_options,
)
from am_oms.schemas import (
    InstrumentType, OrderCreateRequest, OrderPatchRequest, OrderResponse, OrderSide, OrderStatus, OrderType,
    PositionListResponse, PositionResponse, PrefsResponse, Venue, WalletCreateRequest, WalletKind,
    WalletListResponse, WalletResponse, WalletSnapshot, money, now, uid,
)
from am_oms.session import phase_from_status

SEED = Decimal("1000000.00")
_ALLOWED_PRODUCT = {"", "INVESTING", "CNC", "DELIVERY"}
_INDEX_UNDERLYINGS = {
    "NIFTY", "NIFTY 50", "NIFTY50", "BANKNIFTY", "NIFTY BANK",
    "FINNIFTY", "MIDCPNIFTY", "SENSEX", "BANKEX",
}


def _rej(code: str, msg: str, **d):
    raise BadRequestError(msg, error_code=code, details=d)


def _is_index_derivative(symbol: str, option=None, future=None) -> bool:
    for leg in (option, future):
        u = leg.get("underlying") if isinstance(leg, dict) else getattr(leg, "underlying", None)
        if u:
            uu = str(u).strip().upper()
            return uu in _INDEX_UNDERLYINGS or any(
                uu.startswith(ix) for ix in ("NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "SENSEX", "BANKEX")
            )
    s = str(symbol or "").strip().upper()
    return any(s.startswith(ix) for ix in ("NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "SENSEX", "BANKEX"))


def calculate_short_margin(
    spot: Decimal,
    qty: Decimal,
    symbol: str,
    option=None,
    future=None,
    index_pct: Decimal | None = None,
    stock_pct: Decimal | None = None,
) -> Decimal:
    """Deterministic Phase 1 margin: index 12%, stock 20% of spot * qty (configurable)."""
    if qty <= 0 or spot <= 0:
        return Decimal("0.00")
    s = get_settings()
    pct = (
        Decimal(str(index_pct if index_pct is not None else s.index_margin_pct))
        if _is_index_derivative(symbol, option, future)
        else Decimal(str(stock_pct if stock_pct is not None else s.stock_margin_pct))
    )
    return (spot * qty * pct).quantize(Decimal("0.01"))


def apply_fill(avail: Decimal, reserved: Decimal, pos: Decimal, side: OrderSide, qty: Decimal, px: Decimal):
    n = qty * px
    if side == OrderSide.BUY:
        return avail - n, reserved, pos + qty
    return avail + n, reserved, pos - qty


def reserve_buy(avail: Decimal, reserved: Decimal, qty: Decimal, px: Decimal):
    n = qty * px
    return avail - n, reserved + n


def release_buy(avail: Decimal, reserved: Decimal, qty: Decimal, px: Decimal):
    n = qty * px
    return avail + n, reserved - n


def reserve_margin(avail: Decimal, reserved: Decimal, amount: Decimal) -> tuple[Decimal, Decimal]:
    """Reserve cash/margin for a pending order: available = cash - reserved - blockedMargin."""
    return avail - amount, reserved + amount


def block_margin(avail: Decimal, blocked: Decimal, amount: Decimal) -> tuple[Decimal, Decimal]:
    """Block margin for an open short F&O position: available = cash - reserved - blockedMargin."""
    return avail - amount, blocked + amount


def release_margin(avail: Decimal, blocked: Decimal, amount: Decimal) -> tuple[Decimal, Decimal]:
    """Release blocked margin when covering a short F&O position."""
    rel = min(amount, blocked) if blocked > 0 else Decimal("0.00")
    return avail + rel, blocked - rel


def fill_buy_reserved(avail: Decimal, reserved: Decimal, pos: Decimal, qty: Decimal, res_px: Decimal, fill_px: Decimal):
    avail, reserved = release_buy(avail, reserved, qty, res_px)
    return apply_fill(avail, reserved, pos, OrderSide.BUY, qty, fill_px)


def settle_fill(
    *,
    avail: Decimal,
    blocked_wallet: Decimal,
    pos_qty: Decimal,
    avg_price: Decimal,
    pos_blocked: Decimal,
    pos_realized_pnl: Decimal,
    side: OrderSide,
    qty: Decimal,
    px: Decimal,
    inst_type: InstrumentType,
    symbol: str,
    option=None,
    future=None,
) -> tuple[dict | None, str | None]:
    """Apply fill to wallet and signed position with F&O short margin & close-long-first netting."""
    is_fno = inst_type in (InstrumentType.OPTION, InstrumentType.FUTURE)
    deficit = Decimal("0.00")
    if side == OrderSide.BUY:
        if is_fno and pos_qty < 0:
            abs_pos = abs(pos_qty)
            cover_qty = min(qty, abs_pos)
            rem_qty = qty - cover_qty
            rel_amt = (
                (pos_blocked * cover_qty / abs_pos).quantize(Decimal("0.01"))
                if pos_blocked > 0
                else Decimal("0.00")
            )
            pnl = (avg_price - px) * cover_qty
            avail, blocked_wallet = release_margin(avail, blocked_wallet, rel_amt)
            avail += pnl
            # Floor available balance at 0 so a gap loss on short cover never leaves negative wallet cash.
            if avail < Decimal("0.00"):
                deficit = abs(avail)
                avail = Decimal("0.00")
            pos_blocked = max(Decimal("0.00"), pos_blocked - rel_amt)
            pos_realized_pnl += pnl
            pos_qty += cover_qty
            if pos_qty == 0:
                avg_price = Decimal("0.00")
                pos_blocked = Decimal("0.00")
            if rem_qty > 0:
                if rem_qty * px > avail:
                    return None, "INSUFFICIENT_CASH"
                avail -= rem_qty * px
                pos_qty = rem_qty
                avg_price = px
        else:
            if qty * px > avail:
                return None, "INSUFFICIENT_CASH"
            avail -= qty * px
            new_qty = pos_qty + qty
            avg_price = ((pos_qty * avg_price) + (qty * px)) / new_qty if new_qty > 0 else px
            pos_qty = new_qty
    else:
        if not is_fno:
            if qty > pos_qty:
                return None, "INSUFFICIENT_QTY"
            avail += qty * px
            pos_realized_pnl += (px - avg_price) * qty
            pos_qty -= qty
            if pos_qty == 0:
                avg_price = Decimal("0.00")
        else:
            if pos_qty > 0:
                close_qty = min(qty, pos_qty)
                short_qty = qty - close_qty
                avail += close_qty * px
                pos_realized_pnl += (px - avg_price) * close_qty
                pos_qty -= close_qty
                if pos_qty == 0:
                    avg_price = Decimal("0.00")
                if short_qty > 0:
                    req_margin = calculate_short_margin(px, short_qty, symbol, option, future)
                    if req_margin > avail:
                        return None, "INSUFFICIENT_MARGIN"
                    avail, blocked_wallet = block_margin(avail, blocked_wallet, req_margin)
                    pos_blocked += req_margin
                    pos_qty = -short_qty
                    avg_price = px
            else:
                req_margin = calculate_short_margin(px, qty, symbol, option, future)
                if req_margin > avail:
                    return None, "INSUFFICIENT_MARGIN"
                avail, blocked_wallet = block_margin(avail, blocked_wallet, req_margin)
                pos_blocked += req_margin
                abs_old = abs(pos_qty)
                abs_new = abs_old + qty
                avg_price = ((abs_old * avg_price) + (qty * px)) / abs_new if abs_new > 0 else px
                pos_qty = -abs_new

    return {
        "avail": avail,
        "blocked_wallet": blocked_wallet,
        "pos_qty": pos_qty,
        "avg_price": avg_price,
        "pos_blocked": pos_blocked,
        "pos_realized_pnl": pos_realized_pnl,
        "deficit": deficit,
    }, None


def _snap(w: dict) -> WalletSnapshot:
    return WalletSnapshot(
        available=money(w["available"]),
        reserved=money(w["reserved"]),
        blockedMargin=money(w.get("blockedMargin", 0)),
    )


def _wallet(d: dict) -> WalletResponse:
    return WalletResponse(
        **{
            **d,
            "available": money(d["available"]),
            "reserved": money(d["reserved"]),
            "blockedMargin": money(d.get("blockedMargin", 0)),
        }
    )


def _enum(v):
    return v.value if hasattr(v, "value") else v


def _quote_symbol(value) -> str:
    """Use canonical derivative key when present; equity keeps symbol behavior."""
    if isinstance(value, dict):
        leg = value.get("option") or value.get("future")
        if isinstance(leg, dict) and leg.get("instrumentKey"):
            return str(leg["instrumentKey"]).strip().upper()
        return str(value.get("symbol", "")).strip().upper()
    leg = getattr(value, "option", None) or getattr(value, "future", None)
    if leg is not None and getattr(leg, "instrumentKey", None):
        return str(leg.instrumentKey).strip().upper()
    return str(getattr(value, "symbol", value)).strip().upper()


def _position_symbol(symbol: str, option=None, future=None) -> str:
    """Use canonical instrumentKey for OPTION/FUTURE positions; EQUITY keeps symbol.upper()."""
    for leg in (option, future):
        if isinstance(leg, dict) and leg.get("instrumentKey"):
            return str(leg["instrumentKey"]).strip().upper()
        if leg is not None and getattr(leg, "instrumentKey", None):
            return str(leg.instrumentKey).strip().upper()
    return str(symbol or "").strip().upper()


def _order(d: dict, w: dict) -> OrderResponse:
    return OrderResponse(
        orderId=d["orderId"], walletId=d["walletId"], ownerId=d["ownerId"], venue=_enum(d["venue"]),
        instrumentType=_enum(d["instrumentType"]), symbol=d["symbol"], side=_enum(d["side"]),
        orderType=_enum(d["orderType"]), quantity=d["quantity"], status=_enum(d["status"]),
        fillPrice=d.get("fillPrice"), filledQuantity=d.get("filledQuantity"),
        rejectReason=d.get("rejectReason"), limitPrice=d.get("limitPrice"),
        triggerPrice=d.get("triggerPrice"), targetPrice=d.get("targetPrice"),
        stopLoss=d.get("stopLoss"), trailJump=d.get("trailJump"),
        ocoGroupId=d.get("ocoGroupId"), parentOrderId=d.get("parentOrderId"),
        option=d.get("option"), future=d.get("future"), walletSnapshot=_snap(w), createdAt=d["createdAt"],
        updatedAt=d["updatedAt"], idempotencyKey=d["idempotencyKey"],
    )


class Oms:
    def __init__(self, db: Any, clients: Clients):
        self.db, self.clients = db, clients

    async def create_wallet(self, owner: str, token: str, req: WalletCreateRequest) -> tuple[WalletResponse, int]:
        if req.kind == WalletKind.LIVE:
            _rej("LIVE_NOT_ENABLED", "LIVE wallet is not enabled")
        found = await self.db.wallets.find_one({"ownerId": owner, "kind": "PAPER"})
        if found:
            return _wallet(found), 200
        seed = money(req.seedAmount or SEED)
        try:
            pid, pname = await self.clients.create_journal_portfolio(token, seed)
        except httpx.HTTPError as e:
            raise APIException("Journal portfolio create failed", error_code="JOURNAL_UNAVAILABLE", status_code=502) from e
        t = now()
        doc = {
            "walletId": uid(), "kind": "PAPER", "currency": req.currency, "available": seed,
            "reserved": money(0), "blockedMargin": money(0), "portfolioId": pname, "portfolioUuid": pid, "ownerId": owner,
            "createdAt": t, "updatedAt": t,
        }
        await self.db.wallets.insert_one(doc)
        return _wallet(doc), 201

    async def list_wallets(self, owner: str, kind: str | None) -> WalletListResponse:
        q: dict = {"ownerId": owner}
        if kind:
            q["kind"] = kind
        return WalletListResponse(items=[_wallet(x) for x in await self.db.wallets.find(q).to_list(50)])

    async def get_wallet(self, owner: str, wallet_id: str) -> WalletResponse:
        return _wallet(await self._wallet(owner, wallet_id))

    async def list_positions(self, owner: str, wallet_id: str) -> PositionListResponse:
        await self._wallet(owner, wallet_id)
        rows = await self.db.positions.find({"walletId": wallet_id}).to_list(100)
        return PositionListResponse(items=[
            PositionResponse(
                walletId=r["walletId"], symbol=r["symbol"], qty=money(r.get("qty", 0)),
                avgPrice=money(r["avgPrice"]) if r.get("avgPrice") is not None else None,
                blockedMargin=money(r.get("blockedMargin", 0)),
                realizedPnl=money(r.get("realizedPnl", 0)),
                instrumentType=r.get("instrumentType"), option=r.get("option"), future=r.get("future"),
            )
            for r in rows if Decimal(str(r.get("qty", 0))) != 0
        ])

    async def create_order(self, owner: str, _token: str, key: str, req: OrderCreateRequest) -> tuple[OrderResponse, int]:
        existing = await self.db.orders.find_one({"ownerId": owner, "idempotencyKey": key})
        if existing:
            return _order(existing, await self._wallet(owner, existing["walletId"])), 200
        w = await self._wallet(owner, req.walletId)
        t, oid = now(), uid()
        if req.venue == Venue.LIVE:
            return await self._reject(oid, owner, key, req, t, w, "LIVE_NOT_ENABLED")
        if req.instrumentType == InstrumentType.OPTION and req.option is None:
            return await self._reject(oid, owner, key, req, t, w, "OPTION_CONTRACT_REQUIRED")
        if req.instrumentType == InstrumentType.FUTURE and req.future is None:
            return await self._reject(oid, owner, key, req, t, w, "FUTURE_CONTRACT_REQUIRED")
        if req.orderType == OrderType.STOP_LIMIT:
            return await self._reject(oid, owner, key, req, t, w, "STOP_LIMIT_NOT_ENABLED")
        if req.amo:
            return await self._reject(oid, owner, key, req, t, w, "AMO_NOT_SUPPORTED")
        pm = (req.productMode or "Investing").strip().upper()
        if pm not in _ALLOWED_PRODUCT:
            return await self._reject(oid, owner, key, req, t, w, "PRODUCT_NOT_SUPPORTED")

        status = await self.clients.market_status("NSE")
        phase = phase_from_status(status)
        engine = PaperExecutionEngine(phase)

        if req.orderType == OrderType.SUPER:
            return await self._create_super(owner, key, req, w, t, oid, engine)
        if req.orderType == OrderType.TRAIL:
            return await self._create_trail(owner, key, req, w, t, oid, engine)
        if req.orderType == OrderType.LIMIT:
            return await self._create_limit(owner, key, req, w, t, oid, engine)
        if req.orderType == OrderType.STOP:
            return await self._create_stop(owner, key, req, w, t, oid, engine)
        return await self._create_market(owner, key, req, w, t, oid, engine)

    async def cancel_order(self, owner: str, order_id: str) -> OrderResponse:
        d = await self.db.orders.find_one({"orderId": order_id, "ownerId": owner})
        if not d:
            raise NotFoundError("Order not found", error_code="NOT_FOUND")
        if _enum(d["status"]) != OrderStatus.ACCEPTED.value:
            _rej("CANCEL_NOT_ENABLED", "Only ACCEPTED orders can be cancelled")
        w = await self._wallet(owner, d["walletId"])
        t = now()
        claimed = await self._claim_cancel(d, t)
        if not claimed:
            d = await self.db.orders.find_one({"orderId": order_id, "ownerId": owner})
            return _order(d, w)
        await self._release_buy_reserve(w, d, t)
        await self._cancel_oco_siblings(d, t)
        d["status"], d["updatedAt"] = OrderStatus.CANCELLED.value, t
        if d.get("filledQuantity") is None:
            d["filledQuantity"] = money(0)
        return _order(d, w)

    async def patch_order(self, owner: str, order_id: str, req: OrderPatchRequest) -> OrderResponse:
        """Atomically edit an ACCEPTED working order using updatedAt CAS and idempotencyKey."""
        if not req.idempotencyKey or not req.idempotencyKey.strip():
            raise APIException("idempotencyKey is required", error_code="INVALID_EDIT", status_code=422)
        if req.limitPrice is None and req.quantity is None:
            raise APIException("At least one editable field (limitPrice or quantity) is required", error_code="INVALID_EDIT", status_code=422)

        d = await self.db.orders.find_one({"orderId": order_id})
        if not d:
            raise NotFoundError("Order not found", error_code="NOT_FOUND")
        if d.get("ownerId") != owner or d.get("walletId") != req.walletId:
            raise APIException("Order does not belong to owner or wallet", error_code="FORBIDDEN", status_code=403)

        # Idempotency check on (ownerId, idempotencyKey)
        existing_idem = await self.db.orders.find_one({"ownerId": owner, "editIdempotencyKey": req.idempotencyKey})
        if existing_idem:
            if (
                existing_idem.get("orderId") == order_id
                and existing_idem.get("walletId") == req.walletId
                and (req.limitPrice is None or str(existing_idem.get("limitPrice")) == str(money(req.limitPrice)))
                and (req.quantity is None or str(existing_idem.get("quantity")) == str(money(req.quantity)))
            ):
                w = await self._wallet(owner, req.walletId)
                return _order(existing_idem, w)
            raise APIException("Idempotency key reused with different payload", error_code="IDEMPOTENCY_CONFLICT", status_code=409)

        if _enum(d.get("status")) != OrderStatus.ACCEPTED.value:
            raise APIException("Only ACCEPTED orders can be edited", error_code="ORDER_NOT_EDITABLE", status_code=409)

        updates: dict = {}
        if req.limitPrice is not None:
            try:
                lp = money(req.limitPrice)
            except Exception:
                raise APIException("Invalid limitPrice", error_code="INVALID_PRICE", status_code=422)
            if lp <= 0:
                raise APIException("limitPrice must be positive", error_code="INVALID_PRICE", status_code=422)
            updates["limitPrice"] = lp

        if req.quantity is not None:
            try:
                qty = money(req.quantity)
            except Exception:
                raise APIException("Invalid quantity", error_code="INVALID_QUANTITY", status_code=422)
            if qty <= 0 or qty != int(qty):
                raise APIException("quantity must be a positive integer", error_code="INVALID_QUANTITY", status_code=422)
            updates["quantity"] = qty

        new_ts = now()
        updates["updatedAt"] = new_ts
        updates["editIdempotencyKey"] = req.idempotencyKey

        updated = await self.db.orders.find_one_and_update(
            {
                "orderId": order_id,
                "ownerId": owner,
                "walletId": req.walletId,
                "status": OrderStatus.ACCEPTED.value,
                "updatedAt": req.updatedAt,
            },
            {"$set": updates},
            return_document=ReturnDocument.AFTER,
        )
        if not updated:
            raise APIException("Order modified concurrently or no longer ACCEPTED", error_code="CONFLICT", status_code=409)

        w = await self._wallet(owner, req.walletId)
        return _order(updated, w)

    async def cancel_all_orders(self, owner: str, wallet_id: str) -> int:
        await self._wallet(owner, wallet_id)
        rows = await self.db.orders.find({
            "ownerId": owner,
            "walletId": wallet_id,
            "status": OrderStatus.ACCEPTED.value,
        }).to_list(500)
        t = now()
        n = 0
        for d in rows:
            claimed = await self._claim_cancel(d, t)
            if not claimed:
                continue
            w = await self._wallet(owner, d["walletId"])
            await self._release_buy_reserve(w, d, t)
            await self._cancel_oco_siblings(d, t)
            n += 1
        return n

    async def _claim_cancel(self, d: dict, t) -> bool:
        """Race-safe ACCEPTED → CANCELLED. Returns False if already filled/cancelled."""
        before = await self.db.orders.find_one({
            "orderId": d["orderId"], "status": OrderStatus.ACCEPTED.value,
        })
        if not before:
            return False
        await self.db.orders.update_one(
            {"orderId": d["orderId"], "status": OrderStatus.ACCEPTED.value},
            {"$set": {
                "status": OrderStatus.CANCELLED.value,
                "updatedAt": t,
                "filledQuantity": before.get("filledQuantity") or money(0),
            }},
        )
        after = await self.db.orders.find_one({"orderId": d["orderId"]})
        return after is not None and _enum(after.get("status")) == OrderStatus.CANCELLED.value

    async def _release_buy_reserve(self, w: dict, d: dict, t) -> None:
        # Only release funds that were actually reserved (prevents phantom cash on short OCO exits).
        if not d.get("fromReserve"):
            return
        res_amt = Decimal(d.get("reservedAmount") or "0.00")
        if res_amt <= 0:
            return
        avail, reserved = Decimal(w["available"]), Decimal(w["reserved"])
        rel = min(res_amt, reserved) if reserved > 0 else Decimal("0.00")
        w["available"], w["reserved"], w["updatedAt"] = money(avail + rel), money(reserved - rel), t
        await self.db.wallets.update_one({"walletId": w["walletId"]}, {"$set": w})

    async def _cancel_oco_siblings(self, d: dict, t) -> None:
        oco = d.get("ocoGroupId")
        if not oco:
            return
        for sib in await self.db.orders.find({"ocoGroupId": oco, "status": OrderStatus.ACCEPTED.value}).to_list(10):
            if sib["orderId"] == d["orderId"]:
                continue
            await self._claim_cancel(sib, t)
            # SELL exits typically have no buy reserve; still attempt release if BUY+limit.
            try:
                w = await self._wallet(d["ownerId"], sib["walletId"])
                await self._release_buy_reserve(w, sib, t)
            except Exception:
                pass

    async def list_orders(
        self,
        owner: str,
        wallet_id: str | None,
        status: str | None,
        from_dt=None,
        to_dt=None,
    ) -> list[OrderResponse]:
        q: dict = {"ownerId": owner}
        if wallet_id:
            q["walletId"] = wallet_id
        if status:
            q["status"] = status
        if from_dt is not None or to_dt is not None:
            created: dict = {}
            if from_dt is not None:
                created["$gte"] = from_dt
            if to_dt is not None:
                created["$lte"] = to_dt
            q["createdAt"] = created
        rows = await self.db.orders.find(q).to_list(200)
        wallet_ids = {d["walletId"] for d in rows}
        wallets = {}
        for wid in wallet_ids:
            found = await self.db.wallets.find_one({"walletId": wid})
            wallets[wid] = found or {"available": "0", "reserved": "0"}
        return [_order(d, wallets.get(d["walletId"], {"available": "0", "reserved": "0"})) for d in rows]

    async def get_prefs(self, owner: str) -> PrefsResponse:
        doc = await self.db.prefs.find_one({"ownerId": owner})
        fav = (doc or {}).get("orderTypeFavorite") or "MARKET"
        return PrefsResponse(ownerId=owner, orderTypeFavorite=fav)

    async def put_prefs(self, owner: str, order_type_favorite: str) -> PrefsResponse:
        fav = (order_type_favorite or "MARKET").strip().upper()
        if fav not in {e.value for e in OrderType}:
            fav = "MARKET"
        t = now()
        existing = await self.db.prefs.find_one({"ownerId": owner})
        if existing:
            await self.db.prefs.update_one(
                {"ownerId": owner},
                {"$set": {"orderTypeFavorite": fav, "updatedAt": t}},
            )
        else:
            await self.db.prefs.insert_one({
                "ownerId": owner, "orderTypeFavorite": fav, "createdAt": t, "updatedAt": t,
            })
        return PrefsResponse(ownerId=owner, orderTypeFavorite=fav)

    async def get_order(self, owner: str, order_id: str) -> OrderResponse:
        d = await self.db.orders.find_one({"orderId": order_id, "ownerId": owner})
        if not d:
            raise NotFoundError("Order not found", error_code="NOT_FOUND")
        return _order(d, await self._wallet(owner, d["walletId"]))

    async def try_match_order(self, d: dict, ltp: Decimal | None = None) -> bool:
        if _enum(d["status"]) != OrderStatus.ACCEPTED.value:
            return False
        if _enum(d.get("venue", Venue.PAPER.value)) != Venue.PAPER.value:
            return False
        if ltp is None:
            ltp = await self.clients.ltp(_quote_symbol(d), last_price_only=True, refresh=False)
        if ltp is None:
            return False
        ot = OrderType(_enum(d["orderType"]))
        side = OrderSide(_enum(d["side"]))
        if ot == OrderType.LIMIT:
            lim = Decimal(d["limitPrice"])
            if not limit_touchable(side, ltp, lim):
                return False
            fill_px = min(ltp, lim) if side == OrderSide.BUY else max(ltp, lim)
            return await self._complete_fill(d, fill_px, from_reserve=bool(d.get("fromReserve", False)))
        if ot == OrderType.STOP:
            trig = Decimal(d.get("triggerPrice") or "0")
            if not stop_touchable(side, ltp, trig):
                return False
            return await self._complete_fill(d, ltp, from_reserve=bool(d.get("fromReserve", False)))
        if ot == OrderType.TRAIL:
            jump = Decimal(d.get("trailJump") or "0")
            peak = Decimal(d.get("trailPeak") or d.get("triggerPrice") or str(ltp))
            if side == OrderSide.SELL:
                if ltp > peak:
                    peak = ltp
                    await self.db.orders.update_one(
                        {"orderId": d["orderId"]},
                        {"$set": {"trailPeak": money(peak), "triggerPrice": money(peak - jump)}},
                    )
                    d["trailPeak"], d["triggerPrice"] = money(peak), money(peak - jump)
                trig = Decimal(d["triggerPrice"])
                if ltp > trig:
                    return False
                return await self._complete_fill(d, ltp, from_reserve=False)
            trough = Decimal(d.get("trailPeak") or str(ltp))
            if ltp < trough:
                trough = ltp
                await self.db.orders.update_one(
                    {"orderId": d["orderId"]},
                    {"$set": {"trailPeak": money(trough), "triggerPrice": money(trough + jump)}},
                )
                d["triggerPrice"] = money(trough + jump)
            if ltp < Decimal(d["triggerPrice"]):
                return False
            return await self._complete_fill(d, ltp, from_reserve=False)
        return False

    async def _create_market(self, owner, key, req, w, t, oid, engine: PaperExecutionEngine):
        code = engine.market_reject_code()
        if code:
            return await self._reject(oid, owner, key, req, t, w, code)
        ltp = await self.clients.ltp(_quote_symbol(req), last_price_only=True, refresh=True)
        if ltp is None:
            return await self._reject(oid, owner, key, req, t, w, "LTP_UNAVAILABLE")
        return await self._fill_now(oid, owner, key, req, w, t, ltp, reserve=False)

    async def _create_limit(self, owner, key, req, w, t, oid, engine: PaperExecutionEngine):
        if not req.limitPrice:
            return await self._reject(oid, owner, key, req, t, w, "VALIDATION")
        lim = Decimal(req.limitPrice)
        if not engine.can_immediate_touch_fill():
            return await self._rest(oid, owner, key, req, w, t, do_reserve=(req.side == OrderSide.BUY), limit=req.limitPrice)
        ltp = await self.clients.ltp(_quote_symbol(req), last_price_only=True, refresh=True)
        if ltp is None:
            return await self._reject(oid, owner, key, req, t, w, "LTP_UNAVAILABLE")
        if limit_touchable(req.side, ltp, lim):
            fill_px = min(ltp, lim) if req.side == OrderSide.BUY else max(ltp, lim)
            return await self._fill_now(oid, owner, key, req, w, t, fill_px, reserve=False, limit=req.limitPrice)
        return await self._rest(oid, owner, key, req, w, t, do_reserve=(req.side == OrderSide.BUY), limit=req.limitPrice)

    async def _create_stop(self, owner, key, req, w, t, oid, engine: PaperExecutionEngine):
        trig = req.triggerPrice or req.stopLoss
        if not trig:
            return await self._reject(oid, owner, key, req, t, w, "VALIDATION")
        if not engine.can_immediate_touch_fill():
            return await self._rest(oid, owner, key, req, w, t, do_reserve=False, trigger=trig)
        ltp = await self.clients.ltp(_quote_symbol(req), last_price_only=True, refresh=True)
        if ltp is None:
            return await self._reject(oid, owner, key, req, t, w, "LTP_UNAVAILABLE")
        if stop_touchable(req.side, ltp, Decimal(trig)):
            return await self._fill_now(oid, owner, key, req, w, t, ltp, reserve=False, trigger=trig)
        return await self._rest(oid, owner, key, req, w, t, do_reserve=False, trigger=trig)

    async def _create_trail(self, owner, key, req, w, t, oid, engine: PaperExecutionEngine):
        if not req.trailJump:
            return await self._reject(oid, owner, key, req, t, w, "VALIDATION")
        # Trail always rests; peak seeded when OPEN LTP available, else rest with jump only.
        ltp = None
        if engine.can_immediate_touch_fill():
            ltp = await self.clients.ltp(_quote_symbol(req), last_price_only=True, refresh=True)
        if ltp is None:
            # Rest without peak until matcher has LTP
            jump = Decimal(req.trailJump)
            doc = self._base_order(oid, owner, key, req, t, OrderStatus.ACCEPTED, None, None, money(0),
                                  trigger=None, trail=req.trailJump)
            doc["trailJump"] = money(jump)
            await self.db.orders.insert_one(doc)
            return _order(doc, w), 201
        if req.side == OrderSide.BUY and Decimal(req.quantity) * ltp > Decimal(w["available"]):
            return await self._reject(oid, owner, key, req, t, w, "INSUFFICIENT_CASH", trail=req.trailJump)
        jump = Decimal(req.trailJump)
        trig = money(ltp - jump if req.side == OrderSide.SELL else ltp + jump)
        doc = self._base_order(oid, owner, key, req, t, OrderStatus.ACCEPTED, None, None, money(0),
                              trigger=trig, trail=req.trailJump)
        doc["trailPeak"] = money(ltp)
        await self.db.orders.insert_one(doc)
        return _order(doc, w), 201

    async def _create_super(self, owner, key, req, w, t, oid, engine: PaperExecutionEngine):
        entry = req.entryType or OrderType.MARKET
        if entry not in (OrderType.MARKET, OrderType.LIMIT):
            entry = OrderType.MARKET
        child = req.model_copy(update={"orderType": entry})
        if entry == OrderType.LIMIT:
            resp, code = await self._create_limit(owner, key, child, w, t, oid, engine)
        else:
            resp, code = await self._create_market(owner, key, child, w, t, oid, engine)
        await self.db.orders.update_one(
            {"orderId": resp.orderId},
            {"$set": {
                "orderType": OrderType.SUPER.value,
                "targetPrice": req.targetPrice,
                "stopLoss": req.stopLoss,
                "entryType": entry.value,
            }},
        )
        d = await self.db.orders.find_one({"orderId": resp.orderId})
        w2 = await self._wallet(owner, req.walletId)
        if d and _enum(d["status"]) == OrderStatus.FILLED.value:
            await self._spawn_oco_exits(owner, d, req.targetPrice, req.stopLoss)
            d = await self.db.orders.find_one({"orderId": resp.orderId})
            w2 = await self._wallet(owner, req.walletId)
        elif d and _enum(d["status"]) == OrderStatus.ACCEPTED.value:
            await self.db.orders.update_one(
                {"orderId": d["orderId"]},
                {"$set": {"pendingOco": True, "targetPrice": req.targetPrice, "stopLoss": req.stopLoss}},
            )
        return _order(d, w2), code

    async def _spawn_oco_exits(self, owner: str, parent: dict, target: str | None, stop: str | None):
        if not target and not stop:
            return
        group, t = uid(), now()
        qty = parent["quantity"]
        sym = parent["symbol"]
        inst_type = InstrumentType(_enum(parent.get("instrumentType", InstrumentType.EQUITY.value)))
        opt = parent.get("option")
        fut = parent.get("future")
        exit_side = OrderSide.SELL if _enum(parent["side"]) == OrderSide.BUY.value else OrderSide.BUY
        wid = parent["walletId"]
        if target:
            lim_req = OrderCreateRequest(
                walletId=wid, venue=Venue.PAPER, instrumentType=inst_type,
                symbol=sym, side=exit_side, orderType=OrderType.LIMIT, quantity=qty,
                limitPrice=target, option=opt, future=fut,
            )
            oid = uid()
            doc = self._base_order(oid, owner, f"oco-tgt-{parent['orderId']}", lim_req, t,
                                  OrderStatus.ACCEPTED, None, None, None, limit=target)
            doc["ocoGroupId"], doc["parentOrderId"] = group, parent["orderId"]
            # OCO exit legs do not reserve upfront cash/margin.
            doc["fromReserve"], doc["reservedAmount"] = False, money(0)
            await self.db.orders.insert_one(doc)
        if stop:
            stop_req = OrderCreateRequest(
                walletId=wid, venue=Venue.PAPER, instrumentType=inst_type,
                symbol=sym, side=exit_side, orderType=OrderType.STOP, quantity=qty,
                triggerPrice=stop, stopLoss=stop, option=opt, future=fut,
            )
            oid = uid()
            doc = self._base_order(oid, owner, f"oco-sl-{parent['orderId']}", stop_req, t,
                                  OrderStatus.ACCEPTED, None, None, None, trigger=stop)
            doc["ocoGroupId"], doc["parentOrderId"] = group, parent["orderId"]
            doc["fromReserve"], doc["reservedAmount"] = False, money(0)
            await self.db.orders.insert_one(doc)
        await self.db.orders.update_one({"orderId": parent["orderId"]}, {"$set": {"ocoGroupId": group}})

    async def _fill_now(self, oid, owner, key, req, w, t, px, reserve=False, limit=None, trigger=None):
        qty = Decimal(req.quantity)
        avail, reserved = Decimal(w["available"]), Decimal(w["reserved"])
        blocked_wallet = Decimal(w.get("blockedMargin", 0))
        pos_sym = _position_symbol(req.symbol, req.option, req.future)
        pos = await self.db.positions.find_one({"walletId": w["walletId"], "symbol": pos_sym}) or {"qty": "0"}
        pq = Decimal(pos.get("qty", 0))
        avg_px = Decimal(pos.get("avgPrice", 0))
        pos_blocked = Decimal(pos.get("blockedMargin", 0))
        pos_pnl = Decimal(pos.get("realizedPnl", 0))
        res, err = settle_fill(
            avail=avail, blocked_wallet=blocked_wallet, pos_qty=pq, avg_price=avg_px,
            pos_blocked=pos_blocked, pos_realized_pnl=pos_pnl,
            side=req.side, qty=qty, px=px, inst_type=req.instrumentType,
            symbol=req.symbol, option=req.option, future=req.future,
        )
        if err:
            return await self._reject(oid, owner, key, req, t, w, err, limit=limit, trigger=trigger)
        return await self._persist_fill(
            oid, owner, key, req, w, t, px, qty,
            res["avail"], reserved, res["pos_qty"],
            blocked_wallet=res["blocked_wallet"],
            avg_price=res["avg_price"],
            pos_blocked=res["pos_blocked"],
            pos_realized_pnl=res["pos_realized_pnl"],
            limit=limit, trigger=trigger,
        )

    async def _rest(self, oid, owner, key, req, w, t, do_reserve=False, limit=None, trigger=None):
        qty = Decimal(req.quantity)
        avail, reserved = Decimal(w["available"]), Decimal(w["reserved"])
        pos_sym = _position_symbol(req.symbol, req.option, req.future)
        pos = await self.db.positions.find_one({"walletId": w["walletId"], "symbol": pos_sym}) or {"qty": "0"}
        pq = Decimal(pos["qty"])
        is_fno = req.instrumentType in (InstrumentType.OPTION, InstrumentType.FUTURE)
        from_reserve = False
        reserved_amt = Decimal("0.00")
        if do_reserve:
            px = Decimal(limit)
            # For closing BUY orders on an existing short F&O position, only reserve cash for net opening qty.
            open_qty = max(Decimal("0"), qty - abs(pq)) if (is_fno and pq < 0) else qty
            if open_qty > 0:
                needed = open_qty * px
                if needed > avail:
                    return await self._reject(oid, owner, key, req, t, w, "INSUFFICIENT_CASH", limit=limit)
                avail, reserved = reserve_margin(avail, reserved, needed)
                w["available"], w["reserved"], w["updatedAt"] = money(avail), money(reserved), t
                await self.db.wallets.update_one({"walletId": w["walletId"]}, {"$set": w})
                from_reserve = True
                reserved_amt = needed
        elif req.side == OrderSide.BUY and trigger is not None:
            open_qty = max(Decimal("0"), qty - abs(pq)) if (is_fno and pq < 0) else qty
            if open_qty > 0 and open_qty * Decimal(trigger) > avail:
                return await self._reject(oid, owner, key, req, t, w, "INSUFFICIENT_CASH", limit=limit, trigger=trigger)
        elif req.side == OrderSide.SELL and req.instrumentType == InstrumentType.EQUITY and qty > pq:
            return await self._reject(oid, owner, key, req, t, w, "INSUFFICIENT_QTY", limit=limit, trigger=trigger)
        elif req.side == OrderSide.SELL and is_fno:
            # Reserve margin for resting short F&O SELL orders (only on net opening short qty).
            short_qty = max(Decimal("0"), qty - pq) if pq > 0 else qty
            ref_px = Decimal(limit) if limit is not None else (Decimal(trigger) if trigger is not None else Decimal("0"))
            if short_qty > 0 and ref_px > 0:
                req_margin = calculate_short_margin(ref_px, short_qty, req.symbol, req.option, req.future)
                if req_margin > avail:
                    return await self._reject(oid, owner, key, req, t, w, "INSUFFICIENT_MARGIN", limit=limit, trigger=trigger)
                avail, reserved = reserve_margin(avail, reserved, req_margin)
                w["available"], w["reserved"], w["updatedAt"] = money(avail), money(reserved), t
                await self.db.wallets.update_one({"walletId": w["walletId"]}, {"$set": w})
                from_reserve = True
                reserved_amt = req_margin
        doc = self._base_order(oid, owner, key, req, t, OrderStatus.ACCEPTED, None, None, None, limit=limit, trigger=trigger)
        doc["fromReserve"] = from_reserve
        doc["reservedAmount"] = money(reserved_amt)
        await self.db.orders.insert_one(doc)
        return _order(doc, w), 201

    async def _complete_fill(self, d: dict, fill_px: Decimal, from_reserve: bool) -> bool:
        w = await self._wallet(d["ownerId"], d["walletId"])
        t = now()
        qty = Decimal(d["quantity"])
        side = OrderSide(_enum(d["side"]))
        inst_type = InstrumentType(_enum(d.get("instrumentType", InstrumentType.EQUITY.value)))
        avail, reserved = Decimal(w["available"]), Decimal(w["reserved"])
        blocked_wallet = Decimal(w.get("blockedMargin", 0))
        pos_sym = _position_symbol(d["symbol"], d.get("option"), d.get("future"))
        pos = await self.db.positions.find_one({"walletId": w["walletId"], "symbol": pos_sym}) or {"qty": "0"}
        pq = Decimal(pos.get("qty", 0))
        avg_px = Decimal(pos.get("avgPrice", 0))
        pos_blocked = Decimal(pos.get("blockedMargin", 0))
        pos_pnl = Decimal(pos.get("realizedPnl", 0))
        if from_reserve:
            res_amt = Decimal(d.get("reservedAmount") or "0.00")
            rel = min(res_amt, reserved) if (res_amt > 0 and reserved > 0) else Decimal("0.00")
            avail += rel
            reserved -= rel
        res, err = settle_fill(
            avail=avail, blocked_wallet=blocked_wallet, pos_qty=pq, avg_price=avg_px,
            pos_blocked=pos_blocked, pos_realized_pnl=pos_pnl,
            side=side, qty=qty, px=fill_px, inst_type=inst_type,
            symbol=d["symbol"], option=d.get("option"), future=d.get("future"),
        )
        if err:
            return False
        w["available"], w["reserved"], w["blockedMargin"], w["updatedAt"] = (
            money(res["avail"]), money(reserved), money(res["blocked_wallet"]), t,
        )
        await self.db.wallets.update_one({"walletId": w["walletId"]}, {"$set": w})
        await self.db.positions.update_one(
            {"walletId": w["walletId"], "symbol": pos_sym},
            {"$set": {
                "walletId": w["walletId"], "symbol": pos_sym, "qty": money(res["pos_qty"]),
                "avgPrice": money(res["avg_price"]),
                "blockedMargin": money(res["pos_blocked"]),
                "realizedPnl": money(res["pos_realized_pnl"]),
                "instrumentType": d.get("instrumentType"), "option": d.get("option"), "future": d.get("future"),
            }},
            upsert=True,
        )
        d["status"], d["fillPrice"], d["filledQuantity"], d["updatedAt"] = (
            OrderStatus.FILLED.value, money(fill_px), money(qty), t,
        )
        await self.db.orders.update_one(
            {"orderId": d["orderId"]},
            {"$set": {"status": d["status"], "fillPrice": d["fillPrice"], "filledQuantity": d["filledQuantity"], "updatedAt": t}},
        )
        event = {
            "eventId": uid(), "source": "am-oms", "dataVersion": "1.0", "orderId": d["orderId"],
            "walletId": w["walletId"], "ownerId": d["ownerId"], "action": side.value,
            "symbol": d["symbol"], "quantity": money(qty), "price": money(fill_px),
            "instrumentType": d.get("instrumentType", "EQUITY"), "portfolioKind": "PAPER",
            "id": w["portfolioUuid"], "portfolioId": w["portfolioId"], "timestamp": t.isoformat(),
        }
        if d.get("option"):
            event["option"] = d["option"]
        if d.get("future"):
            event["future"] = d["future"]
        await self.clients.publish_fill(event)
        oco = d.get("ocoGroupId")
        if oco:
            for sib in await self.db.orders.find({"ocoGroupId": oco, "status": OrderStatus.ACCEPTED.value}).to_list(10):
                if sib["orderId"] == d["orderId"]:
                    continue
                await self.db.orders.update_one(
                    {"orderId": sib["orderId"]},
                    {"$set": {"status": OrderStatus.CANCELLED.value, "updatedAt": t}},
                )
        if d.get("pendingOco"):
            await self._spawn_oco_exits(d["ownerId"], d, d.get("targetPrice"), d.get("stopLoss"))
        return True

    async def _persist_fill(
        self, oid, owner, key, req, w, t, px, qty, avail, reserved, pq,
        blocked_wallet=Decimal("0.00"), avg_price=Decimal("0.00"),
        pos_blocked=Decimal("0.00"), pos_realized_pnl=Decimal("0.00"),
        limit=None, trigger=None,
    ):
        w["available"], w["reserved"], w["blockedMargin"], w["updatedAt"] = (
            money(avail), money(reserved), money(blocked_wallet), t,
        )
        await self.db.wallets.update_one({"walletId": w["walletId"]}, {"$set": w})
        pos_sym = _position_symbol(req.symbol, req.option, req.future)
        opt_dump = req.option.model_dump() if req.option else None
        fut_dump = req.future.model_dump() if req.future else None
        await self.db.positions.update_one(
            {"walletId": w["walletId"], "symbol": pos_sym},
            {"$set": {
                "walletId": w["walletId"], "symbol": pos_sym, "qty": money(pq),
                "avgPrice": money(avg_price),
                "blockedMargin": money(pos_blocked),
                "realizedPnl": money(pos_realized_pnl),
                "instrumentType": req.instrumentType.value,
                "option": opt_dump,
                "future": fut_dump,
            }},
            upsert=True,
        )
        doc = self._base_order(oid, owner, key, req, t, OrderStatus.FILLED, None, money(px), money(qty),
                               limit=limit, trigger=trigger)
        await self.db.orders.insert_one(doc)
        event = {
            "eventId": uid(), "source": "am-oms", "dataVersion": "1.0", "orderId": oid,
            "walletId": w["walletId"], "ownerId": owner, "action": req.side.value,
            "symbol": req.symbol.upper(), "quantity": money(qty), "price": money(px),
            "instrumentType": req.instrumentType.value, "portfolioKind": "PAPER",
            "id": w["portfolioUuid"], "portfolioId": w["portfolioId"], "timestamp": t.isoformat(),
        }
        if opt_dump:
            event["option"] = opt_dump
        if fut_dump:
            event["future"] = fut_dump
        await self.clients.publish_fill(event)
        return _order(doc, w), 201

    async def _reject(self, oid, owner, key, req, t, w, reason, limit=None, trigger=None, trail=None):
        doc = self._base_order(oid, owner, key, req, t, OrderStatus.REJECTED, reason, None, None,
                              limit=limit, trigger=trigger, trail=trail)
        await self.db.orders.insert_one(doc)
        return _order(doc, w), 201

    async def _wallet(self, owner: str, wallet_id: str) -> dict:
        w = await self.db.wallets.find_one({"walletId": wallet_id, "ownerId": owner})
        if not w:
            raise NotFoundError("Wallet not found", error_code="NOT_FOUND")
        return w

    def _base_order(self, oid, owner, key, req, t, status, reason, fill, filled, limit=None, trigger=None, trail=None):
        st = status.value if isinstance(status, OrderStatus) else status
        filled_qty = filled if filled is not None else money(0)
        return {
            "orderId": oid, "walletId": req.walletId, "ownerId": owner, "venue": _enum(req.venue),
            "instrumentType": _enum(req.instrumentType), "symbol": req.symbol.upper(), "side": _enum(req.side),
            "orderType": _enum(req.orderType), "quantity": req.quantity, "status": st,
            "fillPrice": fill, "filledQuantity": filled_qty, "rejectReason": reason,
            "limitPrice": limit or req.limitPrice, "triggerPrice": trigger or req.triggerPrice,
            "targetPrice": req.targetPrice, "stopLoss": req.stopLoss,
            "trailJump": trail or req.trailJump,
            "option": req.option.model_dump() if req.option else None,
            "future": req.future.model_dump() if req.future else None,
            "createdAt": t, "updatedAt": t, "idempotencyKey": key,
        }
