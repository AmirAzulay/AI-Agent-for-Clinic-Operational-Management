package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.EventRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The default pager: logs each page ("[pager] run 12 10:35 PAGE_SENT OC-1: ..."); sends nothing. */
@Component
public class LoggingEdPager implements EdPager {

    private static final Logger log = LoggerFactory.getLogger(LoggingEdPager.class);

    @Override
    public void page(long runId, String clock, EventRecord event) {
        log.info("[pager] run {} {} {} {}: {}", runId, clock, event.type(),
                event.resourceId() == null ? "-" : event.resourceId(), event.detail());
    }
}
