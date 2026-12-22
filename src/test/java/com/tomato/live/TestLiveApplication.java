package com.tomato.live;

import org.springframework.boot.SpringApplication;

public class TestLiveApplication {

	public static void main(String[] args) {
		SpringApplication.from(LiveApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
