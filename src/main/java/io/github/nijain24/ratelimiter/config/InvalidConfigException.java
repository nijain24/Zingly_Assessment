package io.github.nijain24.ratelimiter.config;

import java.util.List;

/** The config file could not be parsed, or parsed but broke one or more rules. Lists every problem found. */
public class InvalidConfigException extends RuntimeException {

    private final List<String> problems;

    public InvalidConfigException(List<String> problems) {
        super("Invalid rate limit config:\n  - " + String.join("\n  - ", problems));
        this.problems = List.copyOf(problems);
    }

    public InvalidConfigException(String problem, Throwable cause) {
        super("Invalid rate limit config: " + problem, cause);
        this.problems = List.of(problem);
    }

    public List<String> problems() {
        return problems;
    }
}
