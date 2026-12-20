package com.netops.platform.core.profile;

import com.netops.platform.core.schedule.SlotParams;
import com.netops.platform.core.schedule.TimeSlot;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 作业编译器：把“生效 Profile + 档位 + 策略”编译为通用 job/v0 作业。
 *
 * <p>编译规则：
 * <ol>
 *   <li>只取 {@code monitor=true} 的指标；</li>
 *   <li>交易时段（TRADING）只保留标量指标（非端口、非计数器、非 table），且一律不生成接口表 table 操作；</li>
 *   <li>非交易档位在策略允许整表采集（{@code allowFullWalk=true}）时追加接口表 table 操作；</li>
 *   <li>get 操作合并为一个（OID 去重、保持声明顺序）；walk 每个指标一个操作；table 每作业一个操作；</li>
 *   <li>采集周期由 {@link SlotParams#intervalFor(TimeSlot, boolean)} 决定。</li>
 * </ol>
 * 编译结果没有任何操作时返回 {@link Optional#empty()}（例如交易时段下仅有端口指标的设备）。
 */
@Component
public class JobCompiler {

    public Optional<Job> compile(CompileRequest request) {
        Objects.requireNonNull(request, "request");
        ResolvedProfile profile = request.profile();
        TimeSlot slot = request.slot();
        SlotParams params = request.params();

        LinkedHashSet<String> getOids = new LinkedHashSet<>();
        List<JobOp> walkOps = new ArrayList<>();
        for (MetricSpec m : profile.metrics().values()) {
            if (!m.monitor()) {
                continue;
            }
            if (slot.isProtected() && !m.scalarForTrading()) {
                continue;
            }
            if (MetricSpec.OP_GET.equals(m.op())) {
                getOids.add(m.oid());
            } else if (MetricSpec.OP_WALK.equals(m.op())) {
                walkOps.add(JobOp.walk(m.oid(), m.maxRows()));
            }
        }

        List<JobOp> ops = new ArrayList<>();
        if (!getOids.isEmpty()) {
            ops.add(JobOp.get(new ArrayList<>(getOids)));
        }
        ops.addAll(walkOps);

        InterfaceTableSpec table = profile.interfaceTable();
        if (!slot.isProtected() && params.allowFullWalk(slot) && table != null && !table.columns().isEmpty()) {
            ops.add(JobOp.table(new ArrayList<>(table.columns().values()), table.resolvedMaxRows()));
        }

        if (ops.isEmpty()) {
            return Optional.empty();
        }
        int intervalSec = params.intervalFor(slot, request.criticalDevice());
        return Optional.of(new Job(Job.PROTOCOL, request.jobId(), request.siteId(), request.deviceId(),
                request.target(), request.credentialRef(), ops, intervalSec, request.timeoutMs(),
                request.retries(), slot.name()));
    }
}
