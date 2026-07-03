package org.apache.dubbo.example.provider;

import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.example.api.DemoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@DubboService
public class DemoServiceImpl implements DemoService {

    private static final Logger log = LoggerFactory.getLogger(DemoServiceImpl.class);

    @Override
    public String hello(String name) {
        log.info("hello({})", name);
        return "Hello, " + name + "!";
    }

    @Override
    public String get(String key) {
        log.info("get({})", key);
        return key + "=" + System.currentTimeMillis();
    }
}
