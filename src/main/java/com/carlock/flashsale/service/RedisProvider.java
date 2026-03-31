package com.carlock.flashsale.service;

import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.ejb.Singleton;
import javax.ejb.Startup;
import java.util.logging.Logger;

/**
 * Manages the Jedis connection pool as an application-scoped singleton.
 */
@Singleton
@Startup
public class RedisProvider {

    private static final Logger LOG = Logger.getLogger(RedisProvider.class.getName());

    private static final String REDIS_HOST = System.getProperty("redis.host", "redis");
    private static final int REDIS_PORT = Integer.parseInt(System.getProperty("redis.port", "6379"));

    private JedisPool pool;

    @PostConstruct
    public void init() {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(20);
        config.setMaxIdle(5);
        pool = new JedisPool(config, REDIS_HOST, REDIS_PORT);
        LOG.info("Redis connection pool initialized: " + REDIS_HOST + ":" + REDIS_PORT);
    }

    @PreDestroy
    public void destroy() {
        if (pool != null && !pool.isClosed()) {
            pool.close();
            LOG.info("Redis connection pool closed.");
        }
    }

    public JedisPool getPool() {
        return pool;
    }
}
