package com.netops.platform.core.collector;

import com.netops.platform.core.profile.Job;
import com.netops.platform.core.schedule.SlotParams;
import com.netops.platform.core.schedule.TimeSlot;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 站点一次调度计算的结果：当前档位、策略快照与该站点全部可执行作业。
 */
public record SiteDispatch(String siteId, TimeSlot slot, Instant nextSwitchAt, boolean tradingDay,
                           String policyVersion, SlotParams params, List<Job> jobs) {

    public SiteDispatch {
        Objects.requireNonNull(siteId, "siteId");
        Objects.requireNonNull(slot, "slot");
        jobs = jobs == null ? List.of() : List.copyOf(jobs);
    }

    public List<Job> jobsForSlot(TimeSlot target) {
        return jobs.stream().filter(j -> target.name().equals(j.slot())).toList();
    }
}
