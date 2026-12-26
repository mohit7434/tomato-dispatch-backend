package com.tomato.support;

import com.tomato.support.DelayClassifier.Assessment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every minute: classifies each order in progress and keeps delay_reports current for ops.
 * One open report per order and reason; it is closed when the delay ends or the order finishes.
 */
@Component
@EnableConfigurationProperties(DelayThresholds.class)
public class DelayScanJob {

    private static final Logger log = LoggerFactory.getLogger(DelayScanJob.class);
    private static final int MAX_ORDERS_PER_SCAN = 2000;

    private final DelayFactsRepository facts;
    private final DelayReportRepository reports;
    private final DelayClassifier classifier;

    public DelayScanJob(DelayFactsRepository facts, DelayReportRepository reports, DelayClassifier classifier) {
        this.facts = facts;
        this.reports = reports;
        this.classifier = classifier;
    }

    @Scheduled(fixedDelayString = "${tomato.support.delay-scan-ms:60000}")
    public void scan() {
        try {
            int late = 0;
            for (DelayFacts f : facts.active(MAX_ORDERS_PER_SCAN)) {
                Assessment a = classifier.classify(f);
                if (a.reason() == DelayReason.ON_TIME) {
                    reports.resolveOthers(f.orderId(), null);
                } else {
                    reports.upsertOpen(f.orderId(), a.reason(), a.stageMinutes(), a.detail());
                    reports.resolveOthers(f.orderId(), a.reason());
                    late++;
                }
            }
            int closed = reports.resolveFinished();
            if (late > 0 || closed > 0) {
                log.info("Delay scan: {} late order(s), {} report(s) closed for finished orders", late, closed);
            }
        } catch (RuntimeException e) {
            log.warn("Delay scan failed; will retry next run", e);
        }
    }
}
