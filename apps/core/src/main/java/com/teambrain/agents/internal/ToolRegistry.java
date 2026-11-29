package com.teambrain.agents.internal;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** The tools an agent may call, by name, with input validation. Nothing outside this list can run. */
@Component
public class ToolRegistry {

    public static class ToolInputException extends RuntimeException {
        ToolInputException(String message) {
            super(message);
        }
    }

    private final Map<String, Tool<?, ?>> tools = new LinkedHashMap<>();
    private final Validator validator;

    ToolRegistry(List<Tool<?, ?>> all, Validator validator) {
        all.stream().sorted(Comparator.comparing(Tool::name)).forEach(t -> {
            if (tools.put(t.name(), t) != null) {
                throw new IllegalStateException("two tools named " + t.name());
            }
        });
        this.validator = validator;
    }

    public Tool<?, ?> get(String name) {
        var tool = tools.get(name);
        if (tool == null) {
            throw new IllegalArgumentException("unknown tool " + name);
        }
        return tool;
    }

    public List<Tool<?, ?>> all() {
        return List.copyOf(tools.values());
    }

    /** The input, if it is of the tool's type and passes its constraints. */
    public <I> I validate(Tool<I, ?> tool, Object input) {
        if (input == null || !tool.inputType().isInstance(input)) {
            throw new ToolInputException(tool.name() + " needs " + tool.inputType().getSimpleName());
        }
        I typed = tool.inputType().cast(input);
        var violations = validator.validate(typed);
        if (!violations.isEmpty()) {
            throw new ToolInputException(tool.name() + ": " + violations.stream()
                    .map(v -> v.getPropertyPath() + " " + v.getMessage()).sorted().collect(Collectors.joining(", ")));
        }
        return typed;
    }

    static String describe(ConstraintViolation<?> v) {
        return v.getPropertyPath() + " " + v.getMessage();
    }
}
