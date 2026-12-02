package com.servicerequests.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class RequestPages {
  @GetMapping({"/requests", "/requests/{page}", "/reports/overview"})
  String requests() {
    return "forward:/index.html";
  }
}
