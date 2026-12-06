package com.pulseflow.campaign.validation;

import com.pulseflow.campaign.dsl.AudienceCondition;
import com.pulseflow.campaign.dsl.AudienceGroup;
import com.pulseflow.campaign.dsl.CampaignDsl;
import com.pulseflow.campaign.dsl.ValueType;
import com.pulseflow.common.util.BehaviorWindow;
import com.pulseflow.common.util.JsonUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts a validated {@link CampaignDsl} into the existing
 * {@code campaign_rule} JSON shape that {@link com.pulseflow.campaign.decision.DecisionEngine}
 * understands.
 *
 * <p>DecisionEngine's PROFILE rule expects rule_config:</p>
 * <pre>
 * TAG:     {"tagName":"HIGH_VALUE","operator":"EQ","value":"1"}
 * METRIC:  {"metricType":"spend_30d","operator":"GTE","threshold":500}
 * </pre>
 *
 * <p>Boolean tag fields → TAG rule. Numeric fields → METRIC rule.
 * String fields → unsupported in v1 (rejected at validation).</p>
 */
@Component
@RequiredArgsConstructor
public class DslToRuleConverter {

    private final CampaignFieldRegistry fieldRegistry;

    /**
     * Returns one rule_config JSON per validated AND condition.
     */
    public List<ConvertedRule> convert(CampaignDsl dsl) {
        List<ConvertedRule> out = new ArrayList<>();
        AudienceGroup audience = dsl.getAudience();
        if (audience == null || audience.getConditions() == null) return out;

        for (AudienceCondition c : audience.getConditions()) {
            CampaignFieldRegistry.FieldDescriptor fd = fieldRegistry.get(c.getField());
            if (fd == null || !fd.isEnabled()) {
                throw new IllegalArgumentException("Unsupported audience field: " + c.getField());
            }
            Map<String, Object> ruleConfig = new LinkedHashMap<>();
            String ruleName;

            if ("TAG".equals(fd.getSourceType())) {
                ruleConfig.put("tagName", fd.getTagName());
                ruleConfig.put("operator", c.getOperator());
                boolean b = toBoolean(c.getValue());
                ruleConfig.put("value", b ? "1" : "0");
                ruleName = "TAG:" + fd.getTagName();
            } else if ("WINDOW_METRIC".equals(fd.getSourceType()) && fd.getMetricType() != null
                    && BehaviorWindow.METRIC_TYPES.contains(fd.getMetricType())) {
                ruleConfig.put("metricType", fd.getMetricType());
                ruleConfig.put("operator", c.getOperator());
                ruleConfig.put("threshold", toThreshold(c.getValue(), fd.getValueType()));
                ruleName = "METRIC:" + ruleConfig.get("metricType");
            } else {
                throw new IllegalArgumentException("Unsupported audience field: " + c.getField());
            }
            out.add(new ConvertedRule(ruleName, "PROFILE", JsonUtil.toJson(ruleConfig)));
        }
        return out;
    }

    /**
     * 保留 Boolean 值，文本仅将忽略大小写的 true 转为真。
     */
    private boolean toBoolean(Object v) {
        if (v instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(v));
    }

    /** Preserve numeric precision in stored rules. */
    private Number toThreshold(Object v, ValueType type) {
        BigDecimal threshold = new BigDecimal(String.valueOf(v));
        return type == ValueType.INTEGER ? threshold.longValueExact() : threshold;
    }

    /**
     * One converted rule row to insert into campaign_rule.
     */
    public record ConvertedRule(String ruleName, String ruleType, String ruleConfigJson) {}
}
