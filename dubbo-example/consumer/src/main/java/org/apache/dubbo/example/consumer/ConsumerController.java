package org.apache.dubbo.example.consumer;

import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.example.api.DemoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ConsumerController {

    private static final Logger log = LoggerFactory.getLogger(ConsumerController.class);

    @Value("${consumer.group:default}")
    private String consumerGroup;

    @DubboReference(url = "${dubbo.provider.url}", check = false, timeout = 5000, retries = 2)
    private DemoService demoService;

    @GetMapping("/hello/{name}")
    public String hello(@PathVariable String name) {
        return demoService.hello(name);
    }

    @GetMapping("/get/{key}")
    public String get(@PathVariable String key) {
        return demoService.get(key);
    }

    @Scheduled(fixedDelayString = "${consumer.schedule.delay:5000}")
    public void scheduledGet() {
        try {
            String result = demoService.get("tick-" + System.currentTimeMillis());
            log.info("[{}][scheduled] get => {}", consumerGroup, result);
        } catch (Exception e) {
            log.warn("[{}][scheduled] get failed: {}", consumerGroup, e.getMessage());
        }
    }
}
