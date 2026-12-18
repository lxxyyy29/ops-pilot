package com.opspilot.alert.mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsApiKey;
import org.apache.ibatis.annotations.*;
@Mapper public interface OpsApiKeyMapper extends BaseMapper<OpsApiKey> {
 @Select("SELECT * FROM ops_api_key WHERE key_hash=#{hash} AND enabled=1 LIMIT 1")
 OpsApiKey selectEnabledByHash(@Param("hash") String hash);
 @Update("UPDATE ops_api_key SET last_used_at=NOW(3) WHERE id=#{id}")
 int touch(@Param("id") Long id);
}
