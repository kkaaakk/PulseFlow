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

    List<CampaignConfigRow> selectEventConfigs(@Param("eventType") String eventType);
}
