package com.musicupdater.app;

import java.sql.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class CatalogFileLayoutTest {
    @Test public void fileDetailsSurviveBothLayouts() throws Exception {
        for(boolean legacy:new boolean[]{true,false}){
            try(Connection db=DriverManager.getConnection("jdbc:sqlite::memory:");
                    Statement sql=db.createStatement()){
                if(legacy)sql.execute(CatalogAnalysis.FILES.replace(" WITHOUT ROWID",""));
                sql.execute(CatalogAnalysis.FILES);
                String insert="INSERT OR IGNORE INTO catalog_file_info(source,id,url,revision,size,estimate,checked_at) VALUES";
                assertEquals(2,sql.executeUpdate(insert+"('news','1','u','r',42,0,1),('bot','1','v','r',57,0,1)"));
                assertEquals(0,sql.executeUpdate(insert+"('news','1','u','r',0,0,2)"));
                assertEquals(1,sql.executeUpdate("UPDATE catalog_file_info SET size=43 WHERE source='news' AND id='1'"));
                sql.execute("VACUUM");
                try(ResultSet rows=sql.executeQuery("SELECT count(*),sum(size) FROM catalog_file_info")){
                    assertTrue(rows.next());
                    assertEquals(2,rows.getInt(1));
                    assertEquals(100,rows.getInt(2));
                }
            }
        }
    }
}
