package com.game.common.sql;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.math.BigInteger;
import java.sql.*;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

/** 面向JDBC接口验证；测试不改变真实大updateCount，也不把keys行数当受影响行数。 */
class AuthorityConnectionTest {
    private record Fixture(Connection raw,Connection managed,WriterAuthority authority){}
    private Fixture fixture()throws Exception{
        Connection raw=mock(Connection.class);when(raw.getAutoCommit()).thenReturn(true);
        WriterAuthority authority=mock(WriterAuthority.class);
        return new Fixture(raw,AuthorityConnection.wrap(raw,authority),authority);
    }
    private ResultSet keys(BigInteger... values)throws Exception{
        ResultSet keys=mock(ResultSet.class);ResultSetMetaData metadata=mock(ResultSetMetaData.class);
        when(keys.getMetaData()).thenReturn(metadata);when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnType(1)).thenReturn(Types.BIGINT);when(metadata.getColumnTypeName(1)).thenReturn("BIGINT UNSIGNED");
        when(metadata.getColumnName(1)).thenReturn("GENERATED_KEY");when(metadata.getColumnLabel(1)).thenReturn("GENERATED_KEY");
        when(metadata.getColumnClassName(1)).thenReturn(BigInteger.class.getName());when(metadata.isNullable(1)).thenReturn(ResultSetMetaData.columnNoNulls);
        when(metadata.getSchemaName(1)).thenReturn("");when(metadata.getTableName(1)).thenReturn("");when(metadata.getCatalogName(1)).thenReturn("");
        when(keys.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);when(keys.getHoldability()).thenReturn(ResultSet.HOLD_CURSORS_OVER_COMMIT);
        int[] at={-1};when(keys.next()).thenAnswer(call->++at[0]<values.length);
        when(keys.getObject(1)).thenAnswer(call->values[at[0]]);
        when(keys.getString(1)).thenAnswer(call->values[at[0]].toString());
        when(keys.getLong(1)).thenThrow(new SQLDataException("原driver高半区溢出","22003",1264));
        return keys;
    }
    @Test void updateCountAndUnsignedKeysReturnOnlyAfterCommit()throws Exception{
        var f=fixture();PreparedStatement statement=mock(PreparedStatement.class);ResultSet original=keys(new BigInteger("18446744073709551615"));
        when(f.raw.prepareStatement("INSERT INTO business(v) VALUES (?)",Statement.RETURN_GENERATED_KEYS)).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(Integer.MAX_VALUE);when(statement.getGeneratedKeys()).thenReturn(original);
        var managed=f.managed.prepareStatement("INSERT INTO business(v) VALUES (?)",Statement.RETURN_GENERATED_KEYS);
        assertEquals(Integer.MAX_VALUE,managed.executeUpdate());
        var order=inOrder(statement,original,f.raw);order.verify(statement).executeUpdate();order.verify(statement).getGeneratedKeys();order.verify(original).close();order.verify(f.raw).commit();
        var cached=managed.getGeneratedKeys();assertTrue(cached.next());assertInstanceOf(BigInteger.class,cached.getObject(1));
        assertEquals(new BigInteger("18446744073709551615"),cached.getObject("GENERATED_KEY"));
        assertEquals("22003",assertThrows(SQLException.class,()->cached.getLong(1)).getSQLState());
        assertEquals(BigInteger.class.getName(),cached.getMetaData().getColumnClassName(1));assertSame(managed,cached.getStatement());
        managed.close();assertTrue(cached.isClosed());verify(statement,times(1)).executeUpdate();
    }
    @Test void commitReplyLossIsOpaqueUnknownAndDiscardsPhysical()throws Exception{
        var f=fixture();PreparedStatement statement=mock(PreparedStatement.class);when(f.raw.prepareStatement("UPDATE business SET v=1")).thenReturn(statement);
        ResultSet generated=keys(BigInteger.ONE);
        when(statement.executeUpdate()).thenReturn(7);when(statement.getGeneratedKeys()).thenReturn(generated);
        doThrow(new SQLRecoverableException("应答丢失","08S01",3024)).when(f.raw).commit();
        var managed=f.managed.prepareStatement("UPDATE business SET v=1");
        SQLException unknown=assertThrows(SQLException.class,managed::executeUpdate);assertEquals("08007",unknown.getSQLState());assertNull(unknown.getCause());
        assertEquals("08007",assertThrows(SQLException.class,managed::executeUpdate).getSQLState());verify(statement,times(1)).executeUpdate();verify(f.raw,atLeastOnce()).abort(any());verify(f.raw,never()).rollback();
    }
    @Test void secondAutoStatementCannotRunBeforeFirstEof()throws Exception{
        var f=fixture();Statement first=mock(Statement.class),second=mock(Statement.class);when(f.raw.createStatement()).thenReturn(first,second);
        ResultSet rows=mock(ResultSet.class);when(first.executeQuery("SELECT v FROM business")).thenReturn(rows);
        Statement a=f.managed.createStatement(),b=f.managed.createStatement();ResultSet result=a.executeQuery("SELECT v FROM business");
        SQLException blocked=assertThrows(SQLException.class,()->b.executeUpdate("UPDATE business SET v=2"));assertEquals("HY010",blocked.getSQLState());verify(second,never()).executeUpdate(anyString());
        assertSame(a,result.getStatement());assertSame(f.managed,a.getConnection());assertThrows(SQLException.class,()->a.unwrap(first.getClass()));
        result.close();verify(f.authority).verifyReadGate(f.raw);verify(f.authority,never()).begin(f.raw);verify(f.raw,never()).commit();
    }
    @Test void 事务外的纯读一直翻到底也不进写闸门()throws Exception{
        var f=fixture();Statement raw=mock(Statement.class);ResultSet rows=mock(ResultSet.class);
        when(f.raw.createStatement()).thenReturn(raw);when(raw.executeQuery("SELECT v FROM business")).thenReturn(rows);when(rows.next()).thenReturn(true,false);
        ResultSet result=f.managed.createStatement().executeQuery("SELECT v FROM business");
        assertTrue(result.next());assertFalse(result.next());
        verify(f.authority).verifyReadGate(f.raw);verify(f.authority,never()).begin(f.raw);verify(f.raw,never()).commit();
        // 翻到底就让出连接：同一条连接上接着写，这时才进写闸门
        f.managed.createStatement().executeUpdate("UPDATE business SET v=2");
        verify(f.authority).begin(f.raw);verify(f.raw).commit();
    }
    @Test void explicitBatchPreservesDefinite1062PrefixAndCallerDecision()throws Exception{
        var f=fixture();PreparedStatement statement=mock(PreparedStatement.class);when(f.raw.prepareStatement("INSERT INTO business(v) VALUES (?)")).thenReturn(statement);
        BatchUpdateException duplicate=new BatchUpdateException("重复键","23000",1062,new int[]{1,1});when(statement.executeBatch()).thenThrow(duplicate);
        f.managed.setAutoCommit(false);var managed=f.managed.prepareStatement("INSERT INTO business(v) VALUES (?)");managed.addBatch();
        assertSame(duplicate,assertThrows(BatchUpdateException.class,managed::executeBatch));verify(f.raw,never()).commit();verify(f.raw,never()).rollback();
        f.managed.commit();verify(f.raw).commit();verify(f.authority,times(1)).begin(f.raw);
    }
    @Test void autoNativeBatchRejectsBeforeDelegate()throws Exception{
        var f=fixture();PreparedStatement statement=mock(PreparedStatement.class);when(f.raw.prepareStatement("INSERT INTO business(v) VALUES (?)")).thenReturn(statement);
        var managed=f.managed.prepareStatement("INSERT INTO business(v) VALUES (?)");managed.addBatch();assertThrows(SQLFeatureNotSupportedException.class,managed::executeBatch);verify(statement,never()).executeBatch();
    }
    @Test void sqlControlAndUnwrapCannotEscape()throws Exception{
        var f=fixture();assertThrows(SQLException.class,()->f.managed.prepareStatement("UPDATE writer_registry SET state=1"));
        assertThrows(SQLException.class,()->f.managed.prepareStatement("SELECT 1; DELETE FROM business"));
        assertThrows(SQLException.class,()->f.managed.prepareStatement("SET SESSION tidb_snapshot='old'"));
        assertThrows(SQLException.class,()->f.managed.unwrap(f.raw.getClass()));verify(f.raw,never()).prepareStatement(anyString());
    }

    @Test void 整个包在括号里的查询按读放行_括号里只认SELECT()throws Exception{
        for(String sql:java.util.List.of("(SELECT id FROM t WHERE a=? ORDER BY id LIMIT ?) UNION ALL (SELECT id FROM t WHERE b=? ORDER BY id LIMIT ?) ORDER BY id LIMIT ?",
                "( /* 说明 */ (SELECT 1))"))assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate(sql),sql);
        assertEquals(AuthoritySql.Kind.LOCKING_READ,AuthoritySql.validate("(SELECT id FROM t WHERE a=? FOR UPDATE)"));
        for(String sql:java.util.List.of("((","(UPDATE t SET n=1)","(SELECT 1); COMMIT","(WITH x AS (SELECT 1) SELECT * FROM x)","(1)","()",
                "(SELECT 1) INTO OUTFILE 'f'","(SELECT 1 FROM writer_slot FOR UPDATE)"))assertThrows(SQLException.class,()->AuthoritySql.validate(sql),sql);
    }
    @Test void 指明分区的扫描与清理照常按读写放行()throws Exception{
        assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate("SELECT id FROM t PARTITION (p3,p17) WHERE MOD(id,64) IN(?,?) AND due_ms<=? ORDER BY due_ms LIMIT ?"));
        assertEquals(AuthoritySql.Kind.WRITE,AuthoritySql.validate("DELETE FROM t PARTITION (p3,p17) WHERE MOD(id,64) IN(?,?) AND due_ms<? LIMIT ?"));
    }
    @Test void SHOW只放行读一张表的建表原文()throws Exception{
        assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate("SHOW CREATE TABLE chat_send_authority"));
        for(String sql:java.util.List.of("SHOW CREATE TABLE","SHOW TABLES","SHOW GRANTS","SHOW CREATE DATABASE game","SHOW CREATE TABLE a.b",
                "SHOW CREATE TABLE a; SELECT 1","SHOW CREATE TABLE 'a'"))assertThrows(SQLException.class,()->AuthoritySql.validate(sql),sql);
    }
    @Test void heldCursorReentersFenceAfterCommitAndRollback()throws Exception{
        for(boolean commit:new boolean[]{true,false}){
            var f=fixture();Statement raw=mock(Statement.class);ResultSet cursor=mock(ResultSet.class);
            when(f.raw.createStatement()).thenReturn(raw);when(raw.executeQuery("SELECT v FROM business")).thenReturn(cursor);
            f.managed.setAutoCommit(false);ResultSet rows=f.managed.createStatement().executeQuery("SELECT v FROM business");
            if(commit)f.managed.commit();else f.managed.rollback();
            rows.updateRow();rows.insertRow();rows.deleteRow();
            var order=inOrder(f.authority,f.raw,cursor);
            order.verify(f.authority).begin(f.raw);
            if(commit)order.verify(f.raw).commit();else order.verify(f.raw).rollback();
            order.verify(f.authority).begin(f.raw);order.verify(cursor).updateRow();order.verify(cursor).insertRow();order.verify(cursor).deleteRow();
            verify(f.authority,times(2)).begin(f.raw);
        }
    }
    @Test void retiredFenceBlocksHeldCursorBeforeAnyMutation()throws Exception{
        var f=fixture();Statement raw=mock(Statement.class);ResultSet cursor=mock(ResultSet.class);
        when(f.raw.createStatement()).thenReturn(raw);when(raw.executeQuery("SELECT v FROM business")).thenReturn(cursor);
        f.managed.setAutoCommit(false);ResultSet rows=f.managed.createStatement().executeQuery("SELECT v FROM business");f.managed.commit();
        doThrow(new SQLException("本boot已退役","25000")).when(f.authority).begin(f.raw);
        assertThrows(SQLException.class,rows::updateRow);assertThrows(SQLException.class,rows::insertRow);assertThrows(SQLException.class,rows::deleteRow);
        assertThrows(SQLException.class,()->rows.updateString(1,"blocked"));
        verify(cursor,never()).updateRow();verify(cursor,never()).insertRow();verify(cursor,never()).deleteRow();verify(cursor,never()).updateString(anyInt(),anyString());
    }
    @Test void lobLocatorCannotWriteAfterFenceWasRetired()throws Exception{
        var f=fixture();Statement raw=mock(Statement.class);ResultSet cursor=mock(ResultSet.class);Blob blob=mock(Blob.class);
        when(f.raw.createStatement()).thenReturn(raw);when(raw.executeQuery("SELECT v FROM business")).thenReturn(cursor);when(cursor.getBlob(1)).thenReturn(blob);
        f.managed.setAutoCommit(false);Blob managed=f.managed.createStatement().executeQuery("SELECT v FROM business").getBlob(1);f.managed.rollback();
        doThrow(new SQLException("本boot已退役","25000")).when(f.authority).begin(f.raw);
        assertThrows(SQLException.class,()->managed.setBytes(1,new byte[]{1}));assertThrows(SQLException.class,()->managed.truncate(0));
        verify(blob,never()).setBytes(anyLong(),any(byte[].class));verify(blob,never()).truncate(anyLong());
    }
    @Test void writableLobStreamKeepsFenceUntilCloseAndRollbackInvalidatesIt()throws Exception{
        var f=fixture();Blob blob=mock(Blob.class);java.io.OutputStream stream=mock(java.io.OutputStream.class);when(f.raw.createBlob()).thenReturn(blob);when(blob.setBinaryStream(1)).thenReturn(stream);
        Blob managed=f.managed.createBlob();f.managed.setAutoCommit(false);java.io.OutputStream output=managed.setBinaryStream(1);output.write(7);
        assertEquals("HY010",assertThrows(SQLException.class,f.managed::commit).getSQLState());verify(f.raw,never()).commit();
        f.managed.rollback();var order=inOrder(f.authority,stream,f.raw);order.verify(f.authority).begin(f.raw);order.verify(stream).write(7);order.verify(stream).close();order.verify(f.raw).rollback();
        assertThrows(java.io.IOException.class,()->output.write(9));verify(stream,never()).write(9);
    }
    @Test void writableLobStreamFailurePoisonsPhysicalWithoutReplay()throws Exception{
        var f=fixture();Blob blob=mock(Blob.class);java.io.OutputStream stream=mock(java.io.OutputStream.class);when(f.raw.createBlob()).thenReturn(blob);when(blob.setBinaryStream(1)).thenReturn(stream);
        doThrow(new java.io.IOException("应答未知")).when(stream).write(7);
        java.io.OutputStream output=f.managed.createBlob().setBinaryStream(1);
        assertThrows(java.io.IOException.class,()->output.write(7));assertEquals("08007",assertThrows(SQLException.class,f.managed::createStatement).getSQLState());verify(stream,times(1)).write(7);verify(f.raw,atLeastOnce()).abort(any());
    }
    @Test void replayPropertiesAcceptOnlyExplicitFalse()throws Exception{
        for(String key:java.util.List.of("allowMultiQueries","autoReconnect","autoReconnectForPools","reconnectAtTxEnd","createDatabaseIfNotExist")){
            for(String value:java.util.List.of("true","YES","yes","1","unknown","","false ")){
                java.util.Properties properties=new java.util.Properties();properties.setProperty(key,value);
                assertThrows(SQLException.class,()->AuthorityDataSource.validateProperties(properties));
                assertThrows(SQLException.class,()->AuthorityDataSource.validateUrl("jdbc:mysql://127.0.0.1/test?"+key+"="+value));
            }
            java.util.Properties properties=new java.util.Properties();properties.setProperty(key,"FALSE");AuthorityDataSource.validateProperties(properties);AuthorityDataSource.validateUrl("jdbc:mysql://127.0.0.1/test?"+key+"=false");
        }
        assertThrows(SQLException.class,()->AuthorityDataSource.validateUrl("jdbc:mysql://127.0.0.1/test?auto%52econnect=%59ES"));
        assertThrows(SQLException.class,()->AuthorityDataSource.validateUrl("jdbc:mysql://127.0.0.1/test?autoReconnect=false&autoReconnect=YES"));
        java.util.Properties defaults=new java.util.Properties();defaults.setProperty("autoReconnect","YES");
        assertThrows(SQLException.class,()->AuthorityDataSource.validateProperties(new java.util.Properties(defaults)));
    }

    @Test void nestedArrayReferenceStillRequiresCurrentFence()throws Exception{
        var f=fixture();java.sql.Array array=mock(java.sql.Array.class);Ref ref=mock(Ref.class);
        when(f.raw.createArrayOf(eq("business"),any(Object[].class))).thenReturn(array);when(array.getArray()).thenReturn(new Object[]{ref});
        f.managed.setAutoCommit(false);Ref managed=(Ref)((Object[])f.managed.createArrayOf("business",new Object[0]).getArray())[0];
        managed.setObject("first");f.managed.commit();doThrow(new SQLException("已退役","25000")).when(f.authority).begin(f.raw);
        assertThrows(SQLException.class,()->managed.setObject("blocked"));verify(ref).setObject("first");verify(ref,never()).setObject("blocked");
    }
    @Test void helperAclKeepsOwnerAndReplacementGuardsWhileAllowingAncestorCreation()throws Exception{
        java.nio.file.attribute.UserPrincipal current=()->"current",installer=()->"NT SERVICE\\TrustedInstaller",other=()->"other";
        var trusted=java.util.Set.of(current,installer);
        var createOnly=java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(other)
                .setPermissions(java.nio.file.attribute.AclEntryPermission.WRITE_DATA,java.nio.file.attribute.AclEntryPermission.APPEND_DATA).build();
        // 真实C盘根的创建目录ACE不得误判为替换现有Users路径；同样的权限在实际EXE上仍拒绝。
        assertDoesNotThrow(()->WriterAuthority.requireHelperPathAcl(false,installer,java.util.List.of(createOnly),trusted));
        assertEquals("helper可被非受信主体替换",assertThrows(java.io.IOException.class,()->WriterAuthority.requireHelperPathAcl(true,current,java.util.List.of(createOnly),trusted)).getMessage());
        assertEquals("helper owner未取得资格",assertThrows(java.io.IOException.class,()->WriterAuthority.requireHelperPathAcl(false,other,java.util.List.of(createOnly),trusted)).getMessage());
        for(var permission:java.util.List.of(java.nio.file.attribute.AclEntryPermission.WRITE_NAMED_ATTRS,java.nio.file.attribute.AclEntryPermission.DELETE_CHILD,
                java.nio.file.attribute.AclEntryPermission.WRITE_ATTRIBUTES,java.nio.file.attribute.AclEntryPermission.DELETE,java.nio.file.attribute.AclEntryPermission.WRITE_ACL,java.nio.file.attribute.AclEntryPermission.WRITE_OWNER)){
            var replace=java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(other).setPermissions(permission).build();
            assertEquals("helper可被非受信主体替换",assertThrows(java.io.IOException.class,()->WriterAuthority.requireHelperPathAcl(false,installer,java.util.List.of(replace),trusted)).getMessage());
            assertEquals("helper可被非受信主体替换",assertThrows(java.io.IOException.class,()->WriterAuthority.requireHelperPathAcl(true,current,java.util.List.of(replace),trusted)).getMessage());
        }
        var readOnly=java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(other)
                .setPermissions(java.nio.file.attribute.AclEntryPermission.READ_DATA,java.nio.file.attribute.AclEntryPermission.EXECUTE).build();
        assertDoesNotThrow(()->WriterAuthority.requireHelperPathAcl(true,current,java.util.List.of(readOnly),trusted));
        var inheritedOnly=java.nio.file.attribute.AclEntry.newBuilder(createOnly).setFlags(java.nio.file.attribute.AclEntryFlag.INHERIT_ONLY).build();
        assertDoesNotThrow(()->WriterAuthority.requireHelperPathAcl(true,current,java.util.List.of(inheritedOnly),trusted));
    }

    @Test void boundedSelectDeadlineHintsKeepExistingProducerSqlAndDriverBytes()throws Exception{
        // PlayerProfiles.readBatch原列/占位，以及ListingSql.COUNT_SELLER_LISTINGS经原期限hint生成的字面SQL。
        for(String sql:java.util.List.of(
                "SELECT /*+ MAX_EXECUTION_TIME(800) */ player_id, name, level, class_id, gender, appearance_id, zone_id FROM player WHERE player_id IN (?,?)",
                "SELECT /*+ MAX_EXECUTION_TIME(1000) */ COUNT(*) FROM trade_listing WHERE `seller_player_id` = ?")){
            var f=fixture();PreparedStatement driver=mock(PreparedStatement.class);
            when(f.raw.prepareStatement(sql)).thenReturn(driver);
            try(var managed=f.managed.prepareStatement(sql)){
                assertNotSame(driver,managed);
                assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate(sql));
                verify(f.raw).prepareStatement(sql); // 不strip、不重写实际交driver的原SQL。
                verify(driver,never()).executeQuery();
            }
        }
        assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate("SELECT /*+ MAX_EXECUTION_TIME(1) */ 1"));
        assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate("SELECT /*+ MAX_EXECUTION_TIME("+Integer.MAX_VALUE+") */ 1"));
        assertArrayEquals(new long[]{Integer.MAX_VALUE,Integer.MAX_VALUE},AuthoritySql.deadlineCaps(
                "SET SESSION MAX_EXECUTION_TIME="+Integer.MAX_VALUE+",TIDB_DML_MAX_EXECUTION_TIME="+Integer.MAX_VALUE));
        assertArrayEquals(new long[]{0,0},AuthoritySql.deadlineCaps("SET SESSION MAX_EXECUTION_TIME=0,TIDB_DML_MAX_EXECUTION_TIME=0"));
    }

    @Test void selectDeadlineHintDoesNotAdmitOtherHintsLocationsOrControlSql()throws Exception{
        for(String sql:java.util.List.of(
                "SELECT /*+ SET_VAR(sql_mode='ANSI_QUOTES') */ 1",
                "SELECT /*!50000 SQL_NO_CACHE */ 1",
                "SELECT /*T! SET_VAR(tidb_snapshot='old') */ 1",
                "SELECT /* + MAX_EXECUTION_TIME(1) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(0) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(-1) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(01) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1+1) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(?) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1e3) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(2147483648) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(999999999999999999999999) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) SET_VAR(sql_mode='ANSI_QUOTES') */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) MAX_EXECUTION_TIME(2) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) */ /*+ MAX_EXECUTION_TIME(2) */ 1",
                "/*+ MAX_EXECUTION_TIME(1) */ SELECT 1",
                "SELECT 1 /*+ MAX_EXECUTION_TIME(1) */",
                "SELECT (SELECT /*+ MAX_EXECUTION_TIME(1) */ 1)",
                "UPDATE /*+ MAX_EXECUTION_TIME(1) */ business SET v=1",
                "SELECT 1; /*+ MAX_EXECUTION_TIME(1) */",
                "SELECT /*+ MAX_EXECUTION_TIME(1) */ 1; DELETE FROM business",
                "SELECT /*+ MAX_EXECUTION_TIME(1) */ * FROM writer_registry FOR UPDATE",
                "SELECT /*+ MAX_EXECUTION_TIME(1) */ GET_LOCK('x',1)",
                "SELECT /*+ MAX_EXECUTION_TIME(1) */ 1 INTO OUTFILE 'x'")){
            var f=fixture();
            assertEquals("42000",assertThrows(SQLException.class,()->f.managed.prepareStatement(sql),sql).getSQLState());
            verify(f.raw,never()).prepareStatement(anyString());
        }
        assertThrows(SQLException.class,()->AuthoritySql.deadlineCaps(
                "SET SESSION MAX_EXECUTION_TIME=2147483648,TIDB_DML_MAX_EXECUTION_TIME=1"));
    }

    @Test void fixedFirstMatchHintsRemainPerSelectHeadAndKeepDriverSql()throws Exception{
        // RecommendStore两个现producer无exclude时的原SQL；保留五个nested FIRSTMATCH、连接顺序、窗口与参数。
        String mutual="""
                SELECT f2.friend_player_id, COUNT(*) AS mutual
                FROM friend f1 FORCE INDEX (PRIMARY)
                STRAIGHT_JOIN friend f2 FORCE INDEX (PRIMARY) ON f2.player_id = f1.friend_player_id
                WHERE f1.player_id = ?
                  AND f2.friend_player_id <> ?
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend f FORCE INDEX (PRIMARY)
                        WHERE f.player_id = ? AND f.friend_player_id = f2.friend_player_id)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_block b_out FORCE INDEX (PRIMARY)
                        WHERE b_out.player_id = ? AND b_out.blocked_player_id = f2.friend_player_id)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_block b_in FORCE INDEX (PRIMARY)
                        WHERE b_in.player_id = f2.friend_player_id AND b_in.blocked_player_id = ?)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_request r_out FORCE INDEX (PRIMARY)
                        WHERE r_out.from_player_id = ? AND r_out.to_player_id = f2.friend_player_id AND r_out.status = 1)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_request r_in FORCE INDEX (PRIMARY)
                        WHERE r_in.from_player_id = f2.friend_player_id AND r_in.to_player_id = ? AND r_in.status = 1)
                GROUP BY f2.friend_player_id
                ORDER BY mutual DESC, RAND()
                LIMIT ?""";
        String anchor="""
                SELECT c.player_id, 0 AS mutual
                FROM (SELECT DISTINCT player_id FROM friend FORCE INDEX (PRIMARY)
                      WHERE player_id >= ?
                      ORDER BY player_id
                      LIMIT ?) AS c
                WHERE c.player_id <> ?
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend f FORCE INDEX (PRIMARY)
                        WHERE f.player_id = ? AND f.friend_player_id = c.player_id)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_block b_out FORCE INDEX (PRIMARY)
                        WHERE b_out.player_id = ? AND b_out.blocked_player_id = c.player_id)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_block b_in FORCE INDEX (PRIMARY)
                        WHERE b_in.player_id = c.player_id AND b_in.blocked_player_id = ?)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_request r_out FORCE INDEX (PRIMARY)
                        WHERE r_out.from_player_id = ? AND r_out.to_player_id = c.player_id AND r_out.status = 1)
                  AND NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM friend_request r_in FORCE INDEX (PRIMARY)
                        WHERE r_in.from_player_id = c.player_id AND r_in.to_player_id = ? AND r_in.status = 1)
                ORDER BY c.player_id
                LIMIT ?""";
        for(String sql:java.util.List.of(mutual,anchor,
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1",
                "select\t/*+\r\nsemijoin(firstmatch)\t*/ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) MAX_EXECUTION_TIME(2147483647) */ 1",
                "SELECT (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1), (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 2)",
                "SELECT /*+ MAX_EXECUTION_TIME(7) */ 1 WHERE NOT EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 FROM business WHERE v=?)")){
            var f=fixture();PreparedStatement driver=mock(PreparedStatement.class);
            when(f.raw.prepareStatement(sql)).thenReturn(driver);
            try(var managed=f.managed.prepareStatement(sql)){
                assertNotSame(driver,managed);
                assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate(sql));
                verify(f.raw).prepareStatement(sql);
                verify(driver,never()).executeQuery();
            }
        }
    }

    @Test void firstMatchHintGrammarDoesNotAdmitOtherPlansOrDuplicateHeads()throws Exception{
        for(String sql:java.util.List.of(
                "SELECT /*+ SET_VAR(sql_mode='ANSI_QUOTES') SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) SET_VAR(max_execution_time=1) */ 1",
                "SELECT /*+ SEMIJOIN(LOOSESCAN) */ 1",
                "SELECT /*+ SEMIJOIN(MATERIALIZATION) */ 1",
                "SELECT /*+ NO_SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH,LOOSESCAN) */ 1",
                "SELECT /*+ SEMIJOIN(@q FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN (FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN( FIRSTMATCH ) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) MAX_EXECUTION_TIME(2) SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) MAX_EXECUTION_TIME(1) MAX_EXECUTION_TIME(2) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ /*+ SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) */ /*+ SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ /*+ MAX_EXECUTION_TIME(1) */ 1",
                "SELECT /* ordinary */ /*+ SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT -- ordinary\n/*+ SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT 1 /*+ SEMIJOIN(FIRSTMATCH) */",
                "/*+ SEMIJOIN(FIRSTMATCH) */ SELECT 1",
                "SELECT /* + SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+\u00a0SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT (SELECT /*+ MAX_EXECUTION_TIME(1) SEMIJOIN(FIRSTMATCH) */ 1)",
                "SELECT /*+ MAX_EXECUTION_TIME(0) SEMIJOIN(FIRSTMATCH) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) MAX_EXECUTION_TIME(2147483648) */ 1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH), MAX_EXECUTION_TIME(1) */ 1",
                "WITH x AS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1) SELECT 1",
                "INSERT INTO business(v) SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1",
                "DELETE FROM business WHERE EXISTS (SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1)",
                "UPDATE /*+ SEMIJOIN(FIRSTMATCH) */ business SET v=1",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1; DELETE FROM business",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ * FROM writer_registry FOR UPDATE",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ GET_LOCK('x',1)",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ 1 INTO OUTFILE 'x'",
                "SELECT /*+ SEMIJOIN(FIRSTMATCH) */ /*!50000 SQL_NO_CACHE */ 1",
                "SELECT /*T! SET_VAR(tidb_snapshot='old') */ /*+ SEMIJOIN(FIRSTMATCH) */ 1")){
            var f=fixture();
            assertEquals("42000",assertThrows(SQLException.class,()->f.managed.prepareStatement(sql),sql).getSQLState());
            verify(f.raw,never()).prepareStatement(anyString());
        }
    }


    @Test void TiDB推荐有限提示保持normal原SQL且不改期限边界()throws Exception{
        String join="INL_JOIN(f@qb_f, b_out@qb_b_out, b_in@qb_b_in, r_out@qb_r_out, r_in@qb_r_in)";
        // 复用现RecommendSql产生的两种hint头；真实优化计划与SHOW WARNINGS另由owned诊断会话验收。
        for(String sql:java.util.List.of(
                "SELECT /*+ MAX_EXECUTION_TIME(1000) "+join+" INL_JOIN(@qb_fof f2) */ c.player_id FROM "
                        +"(SELECT /*+ QB_NAME(qb_fof) */ f2.player_id FROM friend f2) c WHERE NOT EXISTS "
                        +"(SELECT /*+ QB_NAME(qb_f) */ 1 FROM friend f WHERE f.player_id=c.player_id)",
                "SELECT /*+ "+join+" */ player_id FROM friend",
                "SELECT /*+ MAX_EXECUTION_TIME("+Integer.MAX_VALUE+") "+join+" */ player_id FROM friend")){
            var f=fixture();PreparedStatement driver=mock(PreparedStatement.class);
            when(f.raw.prepareStatement(sql)).thenReturn(driver);
            try(var managed=f.managed.prepareStatement(sql)){
                assertNotSame(driver,managed);
                assertEquals(AuthoritySql.Kind.READ,AuthoritySql.validate(sql));
                verify(f.raw).prepareStatement(sql);
                verify(driver,never()).executeQuery();
            }
        }
    }

    @Test void TiDB提示仍拒注入错位超界期限与normal控制SQL()throws Exception{
        for(String sql:java.util.List.of(
                "SELECT /*+ QB_NAME() */ 1",
                "SELECT /*+ QB_NAME('qb_f') */ 1",
                "SELECT /*+ QB_NAME(qb_f, qb_g) */ 1",
                "SELECT /*+ QB_NAME(abcdefghijklmnopqrstuvwxyzabcdefg) */ 1",
                "SELECT /*+ INL_JOIN() */ 1",
                "SELECT /*+ INL_JOIN(f@qb_f,) */ 1",
                "SELECT /*+ INL_JOIN(f@qb_f, g@qb_g, h@qb_h, i@qb_i, j@qb_j, k@qb_k) */ 1",
                "SELECT /*+ INL_JOIN(f@qb_f) INL_JOIN(@qb_fof f2) INL_JOIN(@qb_more f3) */ 1",
                "SELECT /*+ INL_JOIN(f@qb_f) SET_VAR(tidb_snapshot='old') */ 1",
                "SELECT /*+ QB_NAME(qb_f) SET_VAR(sql_mode='ANSI_QUOTES') */ 1",
                "SELECT /*+ QB_NAME(qb_f; DROP) */ 1",
                "SELECT /*+ QB_NAME(qb_f) */ /*+ QB_NAME(qb_g) */ 1",
                "SELECT /* + QB_NAME(qb_f) */ 1",
                "SELECT /*+\u00a0QB_NAME(qb_f) */ 1",
                "SELECT 1 /*+ QB_NAME(qb_f) */",
                "/*+ QB_NAME(qb_f) */ SELECT 1",
                "UPDATE /*+ QB_NAME(qb_f) */ business SET v=1",
                "SELECT (SELECT /*+ MAX_EXECUTION_TIME(1) INL_JOIN(f@qb_f) */ 1)",
                "SELECT /*+ MAX_EXECUTION_TIME(0) INL_JOIN(f@qb_f) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(2147483648) INL_JOIN(f@qb_f) */ 1",
                "SELECT /*+ MAX_EXECUTION_TIME(1) MAX_EXECUTION_TIME(2) INL_JOIN(f@qb_f) */ 1",
                "SELECT /*+ INL_JOIN(f@qb_f) */ 1; DELETE FROM business",
                "SELECT /*+ QB_NAME(qb_f) */ GET_LOCK('x',1)",
                "SELECT /*+ QB_NAME(qb_f) */ 1 INTO OUTFILE 'x'",
                "SELECT /*+ QB_NAME(qb_f) */ /*!50000 SQL_NO_CACHE */ 1",
                "SHOW WARNINGS",
                "EXPLAIN SELECT v FROM business",
                "SET SESSION tidb_stats_load_sync_wait=10000")){
            var f=fixture();
            assertEquals("42000",assertThrows(SQLException.class,()->f.managed.prepareStatement(sql),sql).getSQLState());
            verify(f.raw,never()).prepareStatement(anyString());
        }
    }

}
