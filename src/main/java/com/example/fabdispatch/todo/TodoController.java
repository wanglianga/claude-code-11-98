package com.example.fabdispatch.todo;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "06-异常待办")
@RestController
@RequestMapping("/api/todos")
public class TodoController {

    private final TodoService todoService;

    public TodoController(TodoService todoService) {
        this.todoService = todoService;
    }

    @Operation(summary = "异常待办列表（status=OPEN/RESOLVED/ALL，默认 OPEN）")
    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false, defaultValue = "OPEN") String status) {
        return todoService.list(status);
    }

    public record ResolveTodoRequest(String note) {
    }

    @Operation(summary = "人工处理/关闭待办")
    @RequireRoles({"QUALITY", "SCHEDULER", "ADMIN"})
    @PostMapping("/{todoNo}/resolve")
    public Map<String, Object> resolve(@PathVariable String todoNo,
                                       @RequestBody(required = false) ResolveTodoRequest req) {
        String note = req == null ? null : req.note();
        return todoService.resolve(todoNo, ActorContext.require().displayName(), note);
    }
}
