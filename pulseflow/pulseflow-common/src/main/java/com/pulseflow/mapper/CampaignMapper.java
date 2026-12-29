package com.pulseflow.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pulseflow.entity.Campaign;
import com.pulseflow.mapper.model.CampaignConfigRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;

import java.util.List;

@Mapper
@Repository
public interface CampaignMapper extends BaseMapper<Campaign> {
    @Select("SELECT * FROM campaign WHERE id = #{id} FOR UPDATE")
    Campaign selectForSummaryUpdate(@Param("id") Long id);

    /** Hold through a page insert or database channel receipt; cancellation takes an exclusive lock. */
    @Select("SELECT * FROM campaign WHERE id = #{id} FOR SHARE")
    Campaign lockForDelivery(@Param("id") Long id);

    @Select("""
            SELECT EXISTS (
              SELECT 1 FROM campaign_ai_draft d
              WHERE d.id = #{sourceDraftId} AND d.revision = #{businessVersion}
                AND d.confirmed_campaign_id = #{id} AND d.operator_id = #{createdBy}
                AND d.validation_status = 'CONFIRMED' AND d.root_id IS NOT NULL
                AND NOT EXISTS (
                  SELECT 1 FROM campaign_ai_draft n
                  WHERE n.root_id = d.root_id AND n.revision > d.revision
                )
            )
            """)
    boolean isCurrentConfirmedDraft(Campaign campaign);

    List<CampaignConfigRow> selectEventConfigs(@Param("eventType") String eventType);
}
