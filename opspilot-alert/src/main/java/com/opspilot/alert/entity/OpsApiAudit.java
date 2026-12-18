package com.opspilot.alert.entity;
import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;
@Data @TableName("ops_api_audit")
public class OpsApiAudit {
 @TableId(type=IdType.AUTO) private Long id;
 private Long apiKeyId; private String principal; private String method;
 private String path; private Integer statusCode; private Long costMs; private LocalDateTime createTime;
}
