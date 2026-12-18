package com.opspilot.adapter;

import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Prometheus exposition 文本适配器：/metrics 标准格式，全语言 exporter 通用。 */
@Component
public class PrometheusTextSignalAdapter implements SignalAdapter {
    public String source() { return "prometheus"; }
    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        if (payload == null) return out;
        for (String line : payload.split("\\R")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2) continue;
            String name = parts[0].replaceAll("\\{.*}", "");
            out.add(new UniversalSignal(source(), "unknown", "INFO",
                    name + "=" + parts[1], parts.length > 2 ? parts[2] : null,
                    Map.of("metric", name, "value", parts[1])));
        }
        return out;
    }
}
