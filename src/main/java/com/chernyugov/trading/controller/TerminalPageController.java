package com.chernyugov.trading.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class TerminalPageController {
    @GetMapping("/pairs.html")
    public String screener() {
        return "forward:/index.html";
    }
}
