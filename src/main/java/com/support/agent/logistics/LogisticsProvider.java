package com.support.agent.logistics;

/**
 * Anti-corruption boundary for logistics tracking. The bundled implementation derives tracking
 * progress from order data; a real carrier/TMS adapter can be plugged in via
 * {@code app.logistics.provider} without touching order, agent or tool code.
 */
public interface LogisticsProvider {

    LogisticsResult query(LogisticsQuery query);
}
