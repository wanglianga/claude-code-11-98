package com.example.fabdispatch.domain;

/**
 * 工艺路线工序。requiredRecipeCode 为该工序要求的炉管配方。
 */
public record RouteStep(
        long id,
        long routeId,
        int seq,
        String stepCode,
        String stepName,
        String requiredRecipeCode,
        int waitLimitMinutes
) {
}
