package com.netops.platform.core.collector;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.profile.MatchInput;
import com.netops.platform.core.profile.ProfileService;
import com.netops.platform.core.profile.ResolvedProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 设备 → 生效 Profile：优先使用设备台账中指定的 {@code profileCode}，未指定或已不存在时按厂商 / 型号 / 版本匹配并兜底 generic-snmp。
 */
@Component
public class DeviceProfileResolver {

    private static final Logger log = LoggerFactory.getLogger(DeviceProfileResolver.class);

    private final ProfileService profiles;

    public DeviceProfileResolver(ProfileService profiles) {
        this.profiles = profiles;
    }

    public ResolvedProfile resolve(String profileCode, String model, String profileVersion) {
        if (profileCode != null && !profileCode.isBlank()) {
            try {
                return profiles.resolve(profileCode.trim());
            } catch (ApiException e) {
                log.warn("设备指定的 Profile 不存在，回退到自动匹配：profileCode={}", profileCode);
            }
        }
        return profiles.match(new MatchInput(null, null, model, profileVersion));
    }
}
