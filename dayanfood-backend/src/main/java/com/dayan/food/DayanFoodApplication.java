package com.dayan.food;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@MapperScan("com.dayan.food.mapper")
@SpringBootApplication
public class DayanFoodApplication {

    public static void main(String[] args) {
        SpringApplication.run(DayanFoodApplication.class, args);
    }
}
