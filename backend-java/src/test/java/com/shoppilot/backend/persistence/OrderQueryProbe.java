package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.OrderMapper;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

/** 仅统计订单业务 SELECT，排除认证以及 JDBC 夹具创建和清理，不进入应用 JAR。 */
@Intercepts(@Signature(type = Executor.class, method = "query",
        args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}))
public class OrderQueryProbe implements Interceptor {
    record Observation(String statement, int connectionId, int isolation, boolean readOnly, boolean autoCommit) { }
    final List<Observation> observations = new ArrayList<>();
    Runnable afterFirstQuery;

    void reset() {
        observations.clear();
        afterFirstQuery = null;
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        var statement = (MappedStatement) invocation.getArgs()[0];
        if (!statement.getId().startsWith(OrderMapper.class.getName() + ".")) return invocation.proceed();
        Connection connection = ((Executor) invocation.getTarget()).getTransaction().getConnection();
        observations.add(new Observation(statement.getId(), System.identityHashCode(connection),
                connection.getTransactionIsolation(), connection.isReadOnly(), connection.getAutoCommit()));
        Object result = invocation.proceed();
        Runnable callback = afterFirstQuery;
        if (callback != null) {
            afterFirstQuery = null;
            callback.run();
        }
        return result;
    }
}
