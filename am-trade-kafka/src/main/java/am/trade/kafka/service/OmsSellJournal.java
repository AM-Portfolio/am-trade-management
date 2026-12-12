package am.trade.kafka.service;

import am.trade.common.models.TradeDetails;
import am.trade.models.kafka.PortfolioSyncEvent;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import java.util.List;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class OmsSellJournal {
    private final MongoTemplate mongoTemplate;
    private final TradeDetailsService tradeDetailsService;
    private final TradeProcessingService tradeProcessingService;
    private final TradeHoldingEventPublisher publisher;

    void apply(String portfolioId, String receiptId, Supplier<Plan> buildPlan) {
        Query portfolio = Query.query(Criteria.where("_id").is(portfolioId));
        mongoTemplate.upsert(portfolio, new Update().setOnInsert("revision", 0L), PortfolioJournal.class);

        while (true) {
            PortfolioJournal journal = mongoTemplate.findById(portfolioId, PortfolioJournal.class);
            if (isComplete(receiptId)) {
                // A previous attempt may have written the receipt before releasing the slot.
                if (journal.active() != null && journal.active().receiptId().equals(receiptId)) {
                    release(journal);
                }
                return;
            }
            if (journal.active() != null) {
                complete(journal);
                continue;
            }

            Plan plan = buildPlan.get();
            Query claim = Query.query(Criteria.where("_id").is(portfolioId)
                    .and("revision").is(journal.revision()).and("active").exists(false));
            if (mongoTemplate.updateFirst(claim, new Update().set("active", plan).inc("revision", 1L),
                    PortfolioJournal.class).getModifiedCount() == 1) {
                complete(new PortfolioJournal(portfolioId, journal.revision() + 1, plan));
                return;
            }
        }
    }

    private void complete(PortfolioJournal journal) {
        Plan plan = journal.active();
        if (!isComplete(plan.receiptId())) {
            if (plan.holdingUpdate() != null) {
                tradeDetailsService.saveOmsSellTrades(plan.before(), plan.after(), journal.revision());
                tradeProcessingService.applyOmsSellTradeChanges(journal.id(), plan.before(), plan.after(), journal.revision());
                // The Portfolio consumer deduplicates by this same event ID after a redelivery.
                publisher.publishHoldingUpdateAndWait(plan.holdingUpdate());
            }
            try {
                mongoTemplate.insert(new Receipt(plan.receiptId()));
            } catch (DuplicateKeyException ignored) {
                // Another attempt finished the same plan.
            }
        }
        release(journal);
    }

    private boolean isComplete(String receiptId) {
        return mongoTemplate.exists(Query.query(Criteria.where("_id").is(receiptId)), Receipt.class);
    }

    private void release(PortfolioJournal journal) {
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(journal.id())
                        .and("revision").is(journal.revision())),
                new Update().unset("active"), PortfolioJournal.class);
    }

    record Plan(String receiptId, List<TradeDetails> before, List<TradeDetails> after, PortfolioSyncEvent holdingUpdate) {}

    @Document("oms_sell_journals")
    record PortfolioJournal(@Id String id, long revision, Plan active) {}

    @Document("oms_sell_receipts")
    record Receipt(@Id String id) {}
}
