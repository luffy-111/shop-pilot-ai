package com.shoppilot.backend.config;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@MapperScan(basePackages = "com.shoppilot.backend.mapper", annotationClass = Mapper.class)
public class MyBatisConfig {
}
