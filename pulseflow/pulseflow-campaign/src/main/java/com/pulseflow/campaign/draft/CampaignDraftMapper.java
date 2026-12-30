package com.pulseflow.campaign.draft;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface CampaignDraftMapper extends BaseMapper<CampaignDraft> {

    @Select("SELECT * FROM campaign_ai_draft WHERE request_id=#{key}")
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    CampaignDraft byRequest(String key);

    // Always serialize on the same physical row before locking the newest revision and campaign.
    @Select("SELECT id FROM campaign_ai_draft WHERE id=(SELECT root_id FROM campaign_ai_draft WHERE id=#{id}) FOR UPDATE")
    Long lockRoot(Long id);

    @Select("SELECT * FROM campaign_ai_draft WHERE root_id=#{root} ORDER BY revision DESC LIMIT 1 FOR UPDATE")
    CampaignDraft lockLatest(Long root);

    @Select("""
        SELECT EXISTS(SELECT 1 FROM campaign_execution WHERE campaign_id=#{id})
            OR EXISTS(SELECT 1 FROM delivery_task WHERE campaign_id=#{id})
        """)
    boolean hasWork(Long id);

    @Update("UPDATE campaign_ai_draft SET root_id=id WHERE id=#{id} AND root_id IS NULL")
    int initializeRoot(Long id);

    @Update("""
        UPDATE campaign_ai_draft
           SET schema_version=#{schemaVersion}, validation_status=#{validationStatus},
               validation_errors_json=#{validationErrorsJson}, warnings_json=#{warningsJson},
               estimated_audience_count=#{estimatedAudienceCount}, profile_data_version=#{profileDataVersion},
               preview_at=#{previewAt}, updated_at=#{updatedAt}
         WHERE id=#{id} AND confirmed_campaign_id IS NULL AND validation_status<>'CONFIRMED'
        """)
    int savePreview(CampaignDraft draft);

    @Select("SELECT * FROM campaign_ai_draft WHERE root_id=#{root} ORDER BY revision DESC LIMIT 1")
    CampaignDraft findLatest(Long root);

    @Select("SELECT * FROM campaign_ai_draft WHERE confirmed_campaign_id=#{campaignId} ORDER BY revision DESC LIMIT 1")
    CampaignDraft byCampaign(Long campaignId);

    @Update("""
        UPDATE campaign SET status='CANCELLED', next_trigger_at=NULL
         WHERE id=#{id} AND source_draft_id=#{draftId} AND status IN ('ACTIVE','DRAFT')
        """)
    int cancel(@Param("id") Long id, @Param("draftId") Long draftId);

    @Update("""
        UPDATE campaign
           SET approval_status=IF(#{approve},'APPROVED','REJECTED'),
               approved_version=IF(#{approve},business_version,NULL),
               reviewed_by=#{actor}, reviewed_at=#{now}, review_reason=#{reason},
               status=IF(#{approve},'ACTIVE','DRAFT')
         WHERE id=#{id} AND status='DRAFT' AND approval_status='PENDING'
           AND business_version=#{revision} AND reviewed_by IS NULL
           AND (NOT #{approve} OR start_time>#{now})
        """)
    int decide(@Param("id") Long id, @Param("revision") Integer revision,
               @Param("actor") Long actor, @Param("approve") boolean approve,
               @Param("reason") String reason, @Param("now") java.time.LocalDateTime now);

    @Getter @Setter
    class View extends CampaignDraft {
        private boolean latest;
        private String approvalStatus;
        private String campaignStatus;
        private String reviewReason;
    }

    @Select("""
        SELECT d.*, c.status AS campaign_status, c.approval_status, c.review_reason,
               NOT EXISTS(SELECT 1 FROM campaign_ai_draft n
                           WHERE n.root_id=d.root_id AND n.revision>d.revision) AS latest
        FROM campaign_ai_draft d
        LEFT JOIN campaign c ON c.id=d.confirmed_campaign_id AND c.source_draft_id=d.id
        WHERE (d.operator_id=#{actor} OR (#{admin} AND c.id IS NOT NULL AND d.operator_id IS NOT NULL))
          AND (#{id} IS NULL OR d.id=#{id})
        ORDER BY IF(#{admin} AND c.status='DRAFT' AND c.approval_status='PENDING',0,1), d.id DESC
        LIMIT 100
        """)
    List<View> visible(@Param("actor") Long actor, @Param("admin") boolean admin, @Param("id") Long id);
}
