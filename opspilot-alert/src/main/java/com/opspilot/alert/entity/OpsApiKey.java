package com.opspilot.alert.entity;
import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;
@Data @TableName("ops_api_key")
public class OpsApiKey {
 @TableId(type=IdType.AUTO) private Long id;
 private String keyName; private String keyHash; private String keyPrefix;
 private String role; private Integer enabled; private Integer dailyQuota;
 private LocalDateTime lastUsedAt; private LocalDateTime createTime;
}
