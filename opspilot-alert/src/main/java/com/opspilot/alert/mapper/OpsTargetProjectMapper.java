package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsTargetProject;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 通用接入项目档案 Mapper
 */
@Mapper
public interface OpsTargetProjectMapper extends BaseMapper<OpsTargetProject> {

    @Select("SELECT * FROM ops_target_project WHERE project_key = #{projectKey} LIMIT 1")
    OpsTargetProject selectByProjectKey(@Param("projectKey") String projectKey);

    @Select("SELECT * FROM ops_target_project ORDER BY id ASC")
    List<OpsTargetProject> selectAllOrdered();
}
