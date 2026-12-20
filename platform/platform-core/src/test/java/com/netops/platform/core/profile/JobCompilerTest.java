package com.netops.platform.core.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.core.schedule.SlotParams;
import com.netops.platform.core.schedule.TimeSlot;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class JobCompilerTest {

    private static ProfileService profiles;
    private static final JobCompiler COMPILER = new JobCompiler();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void init() {
        profiles = new ProfileService();
    }

    private static CompileRequest request(String jobId, String profileCode, TimeSlot slot, boolean critical) {
        return new CompileRequest(jobId, "s-01", "d-1001", "10.10.20.31", "cred://d-1001/snmp",
                profiles.resolve(profileCode), slot, critical, SlotParams.defaults(), null, null);
    }

    @Test
    void standardSlotCompilesGetAndInterfaceTable() {
        Job job = COMPILER.compile(request("j-8f2a1c", "generic-snmp", TimeSlot.STANDARD, false)).orElseThrow();
        assertEquals("job/v0", job.protocol());
        assertEquals("j-8f2a1c", job.jobId());
        assertEquals("s-01", job.siteId());
        assertEquals("d-1001", job.deviceId());
        assertEquals("10.10.20.31", job.target());
        assertEquals("cred://d-1001/snmp", job.credentialRef());
        assertEquals(60, job.intervalSec());
        assertEquals(3000, job.timeoutMs());
        assertEquals(1, job.retries());
        assertEquals("STANDARD", job.slot());
        assertEquals(2, job.ops().size());

        JobOp get = job.ops().get(0);
        assertEquals("get", get.op());
        // 仅 monitor=true 的 sys_uptime；sys_descr / sys_object_id 不入作业
        assertEquals(List.of("1.3.6.1.2.1.1.3.0"), get.oids());

        JobOp table = job.ops().get(1);
        assertEquals("table", table.op());
        assertEquals(9, table.oids().size());
        assertEquals("1.3.6.1.2.1.2.2.1.1", table.oids().get(0));
        assertEquals(512, table.maxRows());
    }

    @Test
    void tradingSlotKeepsOnlyScalarGetMetricsForFortiGate() {
        Job job = COMPILER.compile(request("j-fw", "fortigate-110f-v7-6", TimeSlot.TRADING, true)).orElseThrow();
        assertEquals("TRADING", job.slot());
        assertEquals(120, job.intervalSec());
        assertEquals(1, job.ops().size());
        JobOp get = job.ops().get(0);
        assertEquals("get", get.op());
        assertEquals(List.of(
                "1.3.6.1.2.1.1.3.0",
                "1.3.6.1.4.1.12356.101.4.1.3.0",
                "1.3.6.1.4.1.12356.101.4.1.4.0",
                "1.3.6.1.4.1.12356.101.4.1.5.0",
                "1.3.6.1.4.1.12356.101.4.1.8.0",
                "1.3.6.1.4.1.12356.101.4.1.9.0",
                "1.3.6.1.4.1.12356.101.4.1.10.0",
                "1.3.6.1.4.1.12356.101.4.1.11.0"), get.oids());
    }

    @Test
    void tradingSlotUsesLongerIntervalForNonCriticalDevice() {
        Job job = COMPILER.compile(request("j-fw2", "fortigate-110f-v7-6", TimeSlot.TRADING, false)).orElseThrow();
        assertEquals(300, job.intervalSec());
    }

    @Test
    void tradingSlotKeepsAggregatedScalarWalksButNoInterfaceTable() {
        Job job = COMPILER.compile(request("j-hw", "huawei-vrp", TimeSlot.TRADING, true)).orElseThrow();
        assertEquals(4, job.ops().size());
        assertEquals("get", job.ops().get(0).op());
        assertEquals(List.of("1.3.6.1.2.1.1.3.0"), job.ops().get(0).oids());
        assertEquals("walk", job.ops().get(1).op());
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.5", job.ops().get(1).oid());
        assertEquals(256, job.ops().get(1).maxRows());
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.7", job.ops().get(2).oid());
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.11", job.ops().get(3).oid());
        assertTrue(job.ops().stream().noneMatch(op -> "table".equals(op.op())));
    }

    @Test
    void standardSlotAddsVendorInterfaceColumnsAsTableOp() {
        Job job = COMPILER.compile(request("j-hw2", "huawei-vrp", TimeSlot.STANDARD, false)).orElseThrow();
        assertEquals(5, job.ops().size());
        JobOp table = job.ops().get(4);
        assertEquals("table", table.op());
        assertEquals(11, table.oids().size());
        assertEquals("1.3.6.1.2.1.31.1.1.1.1", table.oids().get(9));
        assertEquals("1.3.6.1.2.1.31.1.1.1.18", table.oids().get(10));
    }

    @Test
    void nightAndPostCloseSlotsFollowPolicyIntervals() {
        assertEquals(60, COMPILER.compile(request(null, "huawei-vrp", TimeSlot.NIGHT, true)).orElseThrow().intervalSec());
        assertEquals(60, COMPILER.compile(request(null, "huawei-vrp", TimeSlot.POST_CLOSE, true)).orElseThrow().intervalSec());
    }

    @Test
    void emptyResultWhenNoOpsApply() {
        // 只有一个端口指标（walk + port=true），交易时段不采集 → 不生成作业
        MetricSpec portMetric = new MetricSpec("if_oper_status", "1.3.6.1.2.1.2.2.1.8", "walk", "integer",
                "", 1.0, "last", true, true, false, true, 512, "端口状态");
        ResolvedProfile onlyPorts = new ResolvedProfile("only-ports", "仅端口", "generic",
                List.of("only-ports"), Map.of(portMetric.name(), portMetric), Map.of(), null);
        CompileRequest req = new CompileRequest(null, "s-01", "d-1", "10.0.0.1", null,
                onlyPorts, TimeSlot.TRADING, false, SlotParams.defaults(), null, null);
        assertTrue(COMPILER.compile(req).isEmpty());

        // 非交易时段可正常生成 walk 作业
        CompileRequest std = new CompileRequest(null, "s-01", "d-1", "10.0.0.1", null,
                onlyPorts, TimeSlot.STANDARD, false, SlotParams.defaults(), null, null);
        Job job = COMPILER.compile(std).orElseThrow();
        assertEquals(1, job.ops().size());
        assertEquals("walk", job.ops().get(0).op());
        assertEquals("1.3.6.1.2.1.2.2.1.8", job.ops().get(0).oid());
    }

    @Test
    void fullWalkDisabledByPolicyRemovesTableOpButKeepsScalars() {
        SlotParams noWalk = SlotParams.fromJson("{\"standard\":{\"intervalSec\":90,\"allowFullWalk\":false}}");
        CompileRequest req = new CompileRequest("j-nw", "s-01", "d-1001", "10.10.20.31", null,
                profiles.resolve("generic-snmp"), TimeSlot.STANDARD, false, noWalk, null, null);
        Job job = COMPILER.compile(req).orElseThrow();
        assertEquals(90, job.intervalSec());
        assertEquals(1, job.ops().size());
        assertEquals("get", job.ops().get(0).op());
    }

    @Test
    void generatedJobIdHasJobPrefix() {
        Job job = COMPILER.compile(request(null, "generic-snmp", TimeSlot.STANDARD, false)).orElseThrow();
        assertTrue(job.jobId().matches("j-[0-9a-f]{8}"), job.jobId());
    }

    @Test
    void serializesJobV0ContractExactly() throws Exception {
        Job job = COMPILER.compile(request("j-8f2a1c", "generic-snmp", TimeSlot.STANDARD, false)).orElseThrow();
        String json = MAPPER.writeValueAsString(job);
        String expected = "{\"protocol\":\"job/v0\",\"jobId\":\"j-8f2a1c\",\"siteId\":\"s-01\",\"deviceId\":\"d-1001\","
                + "\"target\":\"10.10.20.31\",\"credentialRef\":\"cred://d-1001/snmp\",\"ops\":["
                + "{\"op\":\"get\",\"oids\":[\"1.3.6.1.2.1.1.3.0\"]},"
                + "{\"op\":\"table\",\"oids\":[\"1.3.6.1.2.1.2.2.1.1\",\"1.3.6.1.2.1.2.2.1.2\",\"1.3.6.1.2.1.2.2.1.3\","
                + "\"1.3.6.1.2.1.2.2.1.5\",\"1.3.6.1.2.1.2.2.1.7\",\"1.3.6.1.2.1.2.2.1.8\",\"1.3.6.1.2.1.31.1.1.1.15\","
                + "\"1.3.6.1.2.1.31.1.1.1.6\",\"1.3.6.1.2.1.31.1.1.1.10\"],\"maxRows\":512}],"
                + "\"intervalSec\":60,\"timeoutMs\":3000,\"retries\":1,\"slot\":\"STANDARD\"}";
        assertEquals(expected, json);
    }

    @Test
    void serializesWalkOpWithoutOidsField() throws Exception {
        Job job = COMPILER.compile(request("j-hw-json", "huawei-vrp", TimeSlot.TRADING, false)).orElseThrow();
        JsonNode root = MAPPER.readTree(MAPPER.writeValueAsString(job));
        JsonNode walk = root.get("ops").get(1);
        assertEquals("walk", walk.get("op").asText());
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.5", walk.get("oid").asText());
        assertEquals(256, walk.get("maxRows").asInt());
        assertFalse(walk.has("oids"));
        assertFalse(root.get("ops").get(0).has("oid"));
        assertFalse(root.get("ops").get(0).has("maxRows"));
    }

    @Test
    void compileRequestValidatesInputs() {
        assertThrows(IllegalArgumentException.class, () -> new CompileRequest("j", "s", "d", "10.0.0.1", null,
                profiles.resolve("generic-snmp"), TimeSlot.STANDARD, false, SlotParams.defaults(), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new CompileRequest("j", "s", "d", "10.0.0.1", null,
                profiles.resolve("generic-snmp"), TimeSlot.STANDARD, false, SlotParams.defaults(), 3000, -1));
    }

    @Test
    void resolvedMetricsKeepDeclarationOrderForDedup() {
        // 同一 OID 在 get 指标中只出现一次
        MetricSpec m1 = MetricSpec.get("a_one", "1.3.6.1.2.1.1.3.0", "ticks", "a");
        MetricSpec m2 = MetricSpec.get("a_two", "1.3.6.1.2.1.1.3.0", "ticks", "b");
        Map<String, MetricSpec> map = new LinkedHashMap<>();
        map.put(m1.name(), m1);
        map.put(m2.name(), m2);
        ResolvedProfile profile = new ResolvedProfile("dup", "重复 OID", "generic", List.of("dup"), map, Map.of(), null);
        Job job = COMPILER.compile(new CompileRequest("j-dup", "s", "d", "10.0.0.1", null, profile,
                TimeSlot.STANDARD, false, SlotParams.defaults(), null, null)).orElseThrow();
        assertEquals(List.of("1.3.6.1.2.1.1.3.0"), job.ops().get(0).oids());
        Optional<JobOp> only = job.ops().stream().findFirst();
        assertTrue(only.isPresent());
    }
}
