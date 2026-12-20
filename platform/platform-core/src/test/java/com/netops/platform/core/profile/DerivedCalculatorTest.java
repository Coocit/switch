package com.netops.platform.core.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DerivedCalculatorTest {

    @Test
    void computesCiscoMemoryUsageAsPercentOfSum() {
        DerivedSpec memUsage = new DerivedSpec("mem_usage", DerivedSpec.PERCENT_OF_SUM, "mem_used", "mem_free", 100, "percent", "内存使用率");
        Map<String, Double> out = DerivedCalculator.compute(Map.of("mem_used", 300.0, "mem_free", 700.0), List.of(memUsage));
        assertEquals(30.0, out.get("mem_usage"), 1e-9);
    }

    @Test
    void supportsAllKindsAndDefaultScale() {
        DerivedSpec percent = new DerivedSpec("p", DerivedSpec.PERCENT_OF, "a", "b", 100, "", "");
        DerivedSpec ratio = new DerivedSpec("r", DerivedSpec.RATIO, "a", "b", 1, "", "");
        DerivedSpec sum = new DerivedSpec("s", DerivedSpec.SUM, "a", "b", 1, "", "");
        DerivedSpec diff = new DerivedSpec("d", DerivedSpec.DIFF, "a", "b", 1, "", "");
        Map<String, Double> out = DerivedCalculator.compute(Map.of("a", 3.0, "b", 4.0), List.of(percent, ratio, sum, diff));
        assertEquals(75.0, out.get("p"), 1e-9);
        assertEquals(0.75, out.get("r"), 1e-9);
        assertEquals(7.0, out.get("s"), 1e-9);
        assertEquals(-1.0, out.get("d"), 1e-9);
    }

    @Test
    void skipsMissingOperandsZeroDivisorsAndNonFiniteValues() {
        List<DerivedSpec> specs = List.of(
                new DerivedSpec("p1", DerivedSpec.PERCENT_OF, "a", "zero", 100, "", ""),
                new DerivedSpec("p2", DerivedSpec.PERCENT_OF_SUM, "zero", "zero", 100, "", ""),
                new DerivedSpec("missing", DerivedSpec.SUM, "a", "absent", 1, "", ""),
                new DerivedSpec("nan", DerivedSpec.SUM, "bad", "a", 1, "", ""));
        Map<String, Double> out = DerivedCalculator.compute(Map.of("a", 1.0, "zero", 0.0, "bad", Double.NaN), specs);
        assertTrue(out.isEmpty(), out.toString());
    }

    @Test
    void laterDerivedMetricCanReferenceEarlierResult() {
        DerivedSpec first = new DerivedSpec("first", DerivedSpec.SUM, "a", "b", 1, "", "");
        DerivedSpec second = new DerivedSpec("second", DerivedSpec.DIFF, "first", "b", 1, "", "");
        Map<String, Double> out = DerivedCalculator.compute(Map.of("a", 10.0, "b", 4.0), List.of(first, second));
        assertEquals(14.0, out.get("first"), 1e-9);
        assertEquals(10.0, out.get("second"), 1e-9);
    }

    @Test
    void nullInputsYieldEmptyMap() {
        assertTrue(DerivedCalculator.compute(null, null).isEmpty());
        assertTrue(DerivedCalculator.compute(Map.of("a", 1.0), null).isEmpty());
    }
}
