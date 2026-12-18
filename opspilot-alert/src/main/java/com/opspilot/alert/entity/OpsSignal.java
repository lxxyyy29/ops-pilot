package com.opspilot.alert.entity;
import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;
@Data @TableName("ops_signal")
public class OpsSignal {
 @TableId(type=IdType.AUTO) private Long id;
 private String source; private String serviceName; private String severity;
 private String message; private String signalTime; private String attributesJson;
 private String fingerprint; private Long ticketId; private LocalDateTime createTime;
}
