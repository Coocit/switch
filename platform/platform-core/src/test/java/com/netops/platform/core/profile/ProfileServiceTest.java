package com.netops.platform.core.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.ErrorCodes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

class ProfileServiceTest {

    private static ProfileService service;

    @BeforeAll
    static void loadClasspathProfiles() {
        service = new ProfileService();
    }

    @Test
    void loadsAllBuiltInProfiles() {
        List<String> codes = service.all().stream().map(Profile::code).sorted().toList();
        assertEquals(List.of(
                "cisco-ios",
                "fortigate-110f",
                "fortigate-110f-v7-6",
                "fortigate-common",
                "generic-snmp",
                "h3c-comware",
                "huawei-vrp",
                "ruijie-rgos"), codes);
    }

    @Test
    void resolvesFortigateThreeLayerChain() {
        ResolvedProfile p = service.resolve("fortigate-110f-v7-6");
        assertEquals(List.of("generic-snmp", "fortigate-common", "fortigate-110f", "fortigate-110f-v7-6"), p.layers());
        assertEquals("fortigate-110f-v7-6", p.code());
        assertEquals("fortinet", p.vendor());

        // 继承自 generic-snmp 的系统指标
        assertEquals("1.3.6.1.2.1.1.3.0", p.metric("sys_uptime").orElseThrow().oid());
        // 继承自 fortigate-common 的标量指标
        assertEquals("1.3.6.1.4.1.12356.101.4.1.3.0", p.metric("cpu_usage").orElseThrow().oid());
        assertEquals("1.3.6.1.4.1.12356.101.4.1.8.0", p.metric("sessions").orElseThrow().oid());
        assertEquals("1.3.6.1.4.1.12356.101.4.1.11.0", p.metric("session_rate_30").orElseThrow().oid());

        // 接口表列合并：通用列 + fortigate-common 追加的 ifName / ifAlias
        InterfaceTableSpec table = p.interfaceTable();
        assertNotNull(table);
        assertEquals("ifTable", table.name());
        assertEquals(512, table.resolvedMaxRows());
        assertTrue(table.columns().keySet().containsAll(List.of("ifIndex", "ifOperStatus", "ifHCInOctets", "ifName", "ifAlias")));
        assertEquals("1.3.6.1.2.1.31.1.1.1.1", table.columns().get("ifName"));

        // 不参与入库的信息类指标默认 monitor=false
        assertFalse(p.metric("sys_descr").orElseThrow().monitor());
        assertFalse(p.metric("fw_version").orElseThrow().monitor());
        assertTrue(p.monitorMetrics().stream().noneMatch(m -> m.name().equals("fw_version") || m.name().equals("sys_descr")));
    }

    @Test
    void resolvesHuaweiMetrics() {
        ResolvedProfile p = service.resolve("huawei-vrp");
        assertEquals(List.of("generic-snmp", "huawei-vrp"), p.layers());
        MetricSpec cpu = p.metric("cpu_usage").orElseThrow();
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.5", cpu.oid());
        assertEquals("walk", cpu.op());
        assertEquals("max", cpu.agg());
        assertEquals(256, cpu.maxRows());
        assertEquals("percent", cpu.unit());
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.7", p.metric("mem_usage").orElseThrow().oid());
        assertEquals("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.11", p.metric("temperature").orElseThrow().oid());
        // 接口表列覆盖：ifName / ifAlias 追加在通用列之后
        assertEquals(List.of("ifIndex", "ifDescr", "ifType", "ifSpeed", "ifAdminStatus", "ifOperStatus",
                        "ifHighSpeed", "ifHCInOctets", "ifHCOutOctets", "ifName", "ifAlias"),
                List.copyOf(p.interfaceTable().columns().keySet()));
    }

    @Test
    void resolvesCiscoDerivedMetricWithDefaultScale() {
        ResolvedProfile p = service.resolve("cisco-ios");
        DerivedSpec mem = p.derived().get("mem_usage");
        assertNotNull(mem);
        assertEquals(DerivedSpec.PERCENT_OF_SUM, mem.kind());
        assertEquals("mem_used", mem.left());
        assertEquals("mem_free", mem.right());
        assertEquals(100.0, mem.scale());
    }

    @Test
    void ruijieProfileDoesNotInventVendorOids() {
        ResolvedProfile p = service.resolve("ruijie-rgos");
        assertTrue(p.metric("cpu_usage").isEmpty());
        assertTrue(p.metric("mem_usage").isEmpty());
        assertNotNull(p.metric("sys_uptime").orElse(null));
    }

    @Test
    void matchesFortiGateModelAndVersionLayers() {
        MatchInput v74 = new MatchInput("1.3.6.1.4.1.12356.101.1.1101",
                "FortiGate-110F v7.4.5 build2662", "FortiGate-110F", "v7.4.5");
        assertEquals("fortigate-110f", service.match(v74).code());

        MatchInput v76 = new MatchInput("1.3.6.1.4.1.12356.101.1.1101",
                "FortiGate-110F v7.6.1 build3400", "FortiGate-110F", "v7.6.1");
        ResolvedProfile resolved = service.match(v76);
        assertEquals("fortigate-110f-v7-6", resolved.code());
        assertEquals(List.of("generic-snmp", "fortigate-common", "fortigate-110f", "fortigate-110f-v7-6"), resolved.layers());

        // 其它型号落到 fortigate-common（型号层不匹配）
        MatchInput f60 = new MatchInput("1.3.6.1.4.1.12356.101.1.600", "FortiGate-60F", "FortiGate-60F", "v7.6.1");
        assertEquals("fortigate-common", service.match(f60).code());
    }

    @Test
    void matchesChineseVendorsBySysDescrAndOid() {
        assertEquals("huawei-vrp", service.match(new MatchInput("1.3.6.1.4.1.2011.2.23.473",
                "Huawei Versatile Routing Platform Software VRP (R) software", "CE6865", "V200R021")).code());
        assertEquals("h3c-comware", service.match(new MatchInput("1.3.6.1.4.1.25506.1.1",
                "H3C Comware Software, Version 7.1.070", "S6520X", "7.1.070")).code());
        assertEquals("cisco-ios", service.match(new MatchInput("1.3.6.1.4.1.9.1.1208",
                "Cisco IOS Software, C2960X Software", "WS-C2960X", "15.2")).code());
        assertEquals("ruijie-rgos", service.match(new MatchInput("1.3.6.1.4.1.4881.1.1.10.2",
                "Ruijie RGOS Software, Version 11.0", "RG-S5750", "11.0")).code());
    }

    @Test
    void fallsBackToGenericWhenNothingMatches() {
        assertEquals("generic-snmp", service.match(new MatchInput("1.3.6.1.4.1.99999.1", "Some Unknown Device", "X1", "1.0")).code());
        assertEquals("generic-snmp", service.match(new MatchInput(null, null, null, null)).code());
        assertEquals("generic-snmp", service.match(null).code());
    }

    @Test
    void unknownProfileThrowsNotFound() {
        ApiException ex = assertThrows(ApiException.class, () -> service.resolve("not-exists"));
        assertEquals(ErrorCodes.NOT_FOUND, ex.getCode());
        assertEquals(404, ex.getHttpStatus());
    }

    // ------------------------------------------------------------------
    // 使用临时目录的自定义 Profile 校验
    // ------------------------------------------------------------------

    private static ProfileService loadDir(Path dir) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        return new ProfileService(resolver, dir.toUri().toString() + "*.yml");
    }

    private static void write(Path dir, String name, String content) throws IOException {
        Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
    }

    private static final String BASE_YML = """
            code: generic-snmp
            name: 通用
            vendor: generic
            priority: 0
            match: {}
            interfaceTable:
              columns:
                ifIndex: "1.3.6.1.2.1.2.2.1.1"
                ifOperStatus: "1.3.6.1.2.1.2.2.1.8"
            metrics:
              - name: sys_uptime
                oid: "1.3.6.1.2.1.1.3.0"
                op: get
                unit: ticks
              - name: sys_descr
                oid: "1.3.6.1.2.1.1.1.0"
                op: get
                type: string
                monitor: false
            """;

    @Test
    void childLayerOverridesAndDisablesParentObjects(@TempDir Path dir) throws IOException {
        write(dir, "generic-snmp.yml", BASE_YML);
        write(dir, "vendor-x.yml", """
                code: vendor-x
                name: 厂商 X
                vendor: x
                priority: 10
                extends: generic-snmp
                match:
                  modelContains: ["X100"]
                disable: [sys_descr]
                interfaceTable:
                  columns:
                    ifName: "1.3.6.1.2.1.31.1.1.1.1"
                metrics:
                  - name: sys_uptime
                    oid: "1.3.6.1.2.1.1.3.9"
                    op: get
                    type: timeticks
                derived:
                  - name: uptime_x
                    kind: sum
                    left: sys_uptime
                    right: sys_uptime
                """);
        ProfileService svc = loadDir(dir);

        ResolvedProfile p = svc.match(new MatchInput(null, null, "Device X100", null));
        assertEquals("vendor-x", p.code());
        assertEquals(List.of("generic-snmp", "vendor-x"), p.layers());
        // 子层覆盖同名指标
        assertEquals("1.3.6.1.2.1.1.3.9", p.metric("sys_uptime").orElseThrow().oid());
        // disable 屏蔽父层对象
        assertTrue(p.metric("sys_descr").isEmpty());
        // 接口表列合并
        assertEquals(List.of("ifIndex", "ifOperStatus", "ifName"), List.copyOf(p.interfaceTable().columns().keySet()));
        // 派生指标默认 scale=1
        assertEquals(1.0, p.derived().get("uptime_x").scale());
    }

    @Test
    void detectsInheritanceCycle(@TempDir Path dir) throws IOException {
        write(dir, "generic-snmp.yml", BASE_YML);
        write(dir, "a.yml", "code: a\nname: A\nextends: b\nmetrics: []\n");
        write(dir, "b.yml", "code: b\nname: B\nextends: a\nmetrics: []\n");
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> loadDir(dir));
        assertTrue(ex.getMessage().contains("循环"), ex.getMessage());
    }

    @Test
    void rejectsMissingParent(@TempDir Path dir) throws IOException {
        write(dir, "generic-snmp.yml", BASE_YML);
        write(dir, "child.yml", "code: child\nname: 子层\nextends: ghost\nmetrics: []\n");
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> loadDir(dir));
        assertTrue(ex.getMessage().contains("ghost"), ex.getMessage());
    }

    @Test
    void rejectsUnknownField(@TempDir Path dir) throws IOException {
        write(dir, "generic-snmp.yml", BASE_YML + "mystery: 1\n");
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> loadDir(dir));
        assertTrue(ex.getMessage().contains("未知字段"), ex.getMessage());
    }

    @Test
    void rejectsInvalidOidAndDuplicateNames(@TempDir Path dir) throws IOException {
        write(dir, "generic-snmp.yml", BASE_YML.replace("1.3.6.1.2.1.1.3.0", "not-an-oid"));
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> loadDir(dir));
        assertTrue(ex.getMessage().contains("OID 无效"), ex.getMessage());

        Path dir2 = Files.createDirectory(dir.resolve("dup"));
        write(dir2, "generic-snmp.yml", BASE_YML + """
                  - name: sys_uptime
                    oid: "1.3.6.1.2.1.1.3.1"
                    op: get
                """);
        IllegalStateException dup = assertThrows(IllegalStateException.class, () -> loadDir(dir2));
        assertTrue(dup.getMessage().contains("重复"), dup.getMessage());
    }

    @Test
    void rejectsEmptyDirectory(@TempDir Path dir) {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> loadDir(dir));
        assertTrue(ex.getMessage().contains("未找到"), ex.getMessage());
    }
}
