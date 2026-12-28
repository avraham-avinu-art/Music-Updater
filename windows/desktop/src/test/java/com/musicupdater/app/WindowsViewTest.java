package com.musicupdater.app;
import static org.junit.Assert.*;
import java.awt.*;
import javax.swing.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import org.junit.Test;

public class WindowsViewTest {
    static void layout(Container parent){
        parent.doLayout();
        for(Component child:parent.getComponents())if(child instanceof Container && child.isVisible())layout((Container)child);
    }
    @Test public void layouts()throws Exception{
        SwingUtilities.invokeAndWait(()->{
            WindowsView.theme();
            var v=new WindowsView();
            v.rows.tracks=java.util.List.of(new WindowsCatalog.Track("news","1","מקהלת מלכות","ניגון של שמחה","",1798234000000L,5344334,1,"audio/mpeg","",""));
            assertTrue(WindowsView.BASE.canDisplayUpTo("מוזיקה 123")==-1);
            assertTrue(WindowsView.BOLD.getFontName(java.util.Locale.ROOT).contains("Bold"));
            v.libraryFiles(new String[]{"first.mp3","second.mp3"});
            v.libraryQuery.setText("SECOND");assertEquals(1,v.library.getModel().getSize());
            v.libraryQuery.setText("");assertEquals(2,v.library.getModel().getSize());
            v.libraryFiles(new String[0]);
            v.showScreen("journal");v.failures(v.rows.tracks);
            v.journalQuery.setText("אין התאמה");assertEquals(0,v.rows.getRowCount());
            v.journalQuery.setText("מלכות");assertEquals(1,v.rows.getRowCount());
            v.journalQuery.setText("");v.showScreen("home");
            v.rows.fireTableDataChanged();
            v.counter.setText(WindowsView.tr("count",1));
            assertFalse(v.actions.get("stop").isVisible());v.busy(true);assertTrue(v.actions.get("stop").isVisible());v.busy(false);
            assertNull(v.results.getTableHeader());
            assertEquals(1,v.results.getColumnCount());
            assertTrue(v.results.getDefaultRenderer(Object.class) instanceof WindowsSongCard);
            v.results.changeSelection(0,0,false,false);assertEquals(1,v.results.getSelectedRowCount());
            v.results.clearSelection();
            java.util.List<String> actions=new java.util.ArrayList<>();v.trackAction=(t,k)->actions.add(k);
            v.results.setSize(640,96);
            for(int x:new int[]{70,24})for(int event:new int[]{501,502})v.results.dispatchEvent(new java.awt.event.MouseEvent(v.results,event,System.currentTimeMillis(),0,x,70,1,false,1));
            assertEquals(java.util.List.of("play","download_track"),actions);assertEquals(0,v.results.getSelectedRowCount());
            v.version.setText(WindowsView.tr("catalog","27/12/2026"));
            for(int[] size:new int[][]{{960,580},{1280,720},{1366,768},{1920,1080}}){
                v.setSize(size[0],size[1]);
                for(String key:new String[]{"home","search","settings","library","journal","sources","search"}){
                    v.showScreen(key);if(key.equals("search"))v.mode(!v.dates);layout(v);layout(v);
                    if(key.equals("settings")){
                        for(String item:java.util.List.of("schedule","storage","filtering","computer")){
                            v.actions.get(item).doClick(0);layout(v);
                            assertTrue(v.actions.get("back_"+item).getParent().getParent().getParent().isVisible());
                            v.actions.get("back_"+item).doClick(0);layout(v);
                        }
                    }
                    if(key.equals("search")&&!v.dates){
                        v.showSaved(java.util.List.of("ניגון","ניגון (2)"));layout(v);layout(v);
                        assertTrue(v.savedDetails.isVisible());assertEquals("ניגון",v.savedLists.getSelectedValue());
                        for(String name:new String[]{"rename","remove","open"})assertTrue(name,v.actions.get(name).getWidth()>=v.actions.get(name).getPreferredSize().width);
                        v.showSaved(java.util.List.of());layout(v);layout(v);
                    }
                    BufferedImage im=new BufferedImage(size[0],size[1],BufferedImage.TYPE_INT_RGB);
                    Graphics2D g=im.createGraphics();v.printAll(g);g.dispose();
                    for(var b:v.actions.values()){
                        if(!b.isVisible()||b.getWidth()==0)continue;
                        assertTrue(key+" "+b.getText(),b.getWidth()>=b.getPreferredSize().width-2);
                    }
                    if(key.equals("search")||key.equals("home"))assertTrue(v.results.getWidth()>500);
                    try{
                        Path target=Files.createDirectories(Path.of("build","screens"));
                        javax.imageio.ImageIO.write(im,"PNG",target.resolve(key+size[0]+v.dates+".png").toFile());
                    }catch(Exception e){throw new IllegalStateException(e);}
                }
            }
        });
    }
}
