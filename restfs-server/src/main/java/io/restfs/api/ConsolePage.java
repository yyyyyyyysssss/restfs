package io.restfs.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class ConsolePage {
    @GetMapping({"/console", "/console/"})
    String index() { return "redirect:/console/index.html"; }
}
