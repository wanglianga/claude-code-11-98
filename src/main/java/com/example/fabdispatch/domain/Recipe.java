package com.example.fabdispatch.domain;

public record Recipe(
        long id,
        String recipeCode,
        String name,
        int durationMinutes,
        String description
) {
}
