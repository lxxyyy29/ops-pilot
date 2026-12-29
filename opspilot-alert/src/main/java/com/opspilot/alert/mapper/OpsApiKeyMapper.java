package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsApiKey;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface OpsApiKeyMapper extends BaseMapper<OpsApiKey> {

    @Select("SELECT * FROM ops_api_key WHERE key_hash=#{hash} AND enabled=1 LIMIT 1")
    OpsApiKey selectEnabledByHash(@Param("hash") String hash);

    @Select("SELECT * FROM ops_api_key ORDER BY id DESC")
    List<OpsApiKey> selectAllOrdered();

    @Update("UPDATE ops_api_key SET last_used_at=NOW(3) WHERE id=#{id}")
    int touch(@Param("id") Long id);

    @Update("UPDATE ops_api_key SET enabled=#{enabled} WHERE id=#{id}")
    int updateEnabled(@Param("id") Long id, @Param("enabled") int enabled);

    @Update("UPDATE ops_api_key SET daily_quota=#{dailyQuota} WHERE id=#{id}")
    int updateDailyQuota(@Param("id") Long id, @Param("dailyQuota") int dailyQuota);
}
