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
    @Test public void libraryLayoutOnlyRendersVisibleRows()throws Exception{
        SwingUtilities.invokeAndWait(()->{
            var view=new WindowsView();
            var files=new String[5000];
            for(int i=0;i<files.length;i++)files[i]="album/song "+i+".mp3";
            int[] calls={0};
            var original=view.library.getCellRenderer();
            view.library.setCellRenderer((list,value,index,selected,focus)->{
                calls[0]++;return original.getListCellRendererComponent(list,value,index,selected,focus);
            });
            view.libraryFiles(files);view.library.getPreferredSize();
            view.libraryQuery.setText("song 4");view.library.getPreferredSize();
            assertEquals(1111,view.library.getModel().getSize());
            view.libraryQuery.setText("");view.library.getPreferredSize();
            assertEquals(0,calls[0]);
            view.library.setSize(800,520);
            var image=new BufferedImage(800,520,BufferedImage.TYPE_INT_RGB);
            var g=image.createGraphics();
            try{g.setClip(0,0,800,520);view.library.paint(g);}finally{g.dispose();}
            assertTrue(calls[0]>0&&calls[0]<=8);
            int ink=0;
            for(int y=8;y<40;y++)for(int x=0;x<755;x++)if(((image.getRGB(x,y)>>16)&255)>160)ink++;
            assertTrue("Library name must be painted",ink>20);
        });
    }
    @Test public void layouts()throws Exception{
        var dir=java.nio.file.Files.createTempDirectory("library");
        var paths=new String[]{dir.resolve("ניגון של שמחה.mp3").toString(),dir.resolve("ניגון של שמחה (2).mp3").toString()};
        for(var file:paths)java.nio.file.Files.writeString(java.nio.file.Path.of(file),"music");
        var copies=WindowsCopies.find(java.util.List.of(paths),()->false);
        for(var file:paths)java.nio.file.Files.delete(java.nio.file.Path.of(file));
        java.nio.file.Files.delete(dir);
        SwingUtilities.invokeAndWait(()->{
            WindowsView.theme();
            var v=new WindowsView();
            var field=new javax.swing.JTextField("5120");
            var presets=(javax.swing.JPanel)WindowsView.quotaPresets(field,1024,5120,10240,20480).getComponent(0);
            assertEquals(WindowsView.ACTIVE,presets.getComponent(1).getBackground());
            ((javax.swing.JButton)presets.getComponent(3)).doClick(0);
            assertEquals("20480",field.getText());
            field.setText("12345");
            assertEquals(WindowsView.BG,presets.getComponent(3).getBackground());
            v.priority("news");
            v.ranks.get(1).setSelectedIndex(4);
            assertEquals("news,bot",v.priority());
            v.ranks.get(0).setSelectedIndex(4);
            assertEquals("bot,news",v.priority());
            v.ranks.get(0).setSelectedIndex(0);
            assertEquals("news",v.priority());
            assertFalse(WindowsView.validPriority("bot,bot"));
            assertFalse(WindowsView.validPriority("news,unknown"));
            v.priority("no_preference");
            v.rows.tracks=java.util.List.of(new WindowsCatalog.Track("news","1","מקהלת מלכות","ניגון של שמחה","",1798234000000L,5344334,1,"audio/mpeg","",""));
            assertTrue(WindowsView.BASE.canDisplayUpTo("מוזיקה 123")==-1);
            assertTrue(WindowsView.BOLD.getFontName(java.util.Locale.ROOT).contains("Bold"));
            v.libraryFiles(new String[]{"first.mp3","second.mp3"});
            v.libraryQuery.setText("SECOND");assertEquals(1,v.library.getModel().getSize());
            v.libraryQuery.setText("");assertEquals(2,v.library.getModel().getSize());
            v.libraryFiles(new String[0]);
            var fixture=v.rows.tracks;v.showScreen("journal");v.failures(fixture);
            v.completed(java.util.List.of(new WindowsLibrary.Entry("news","test","a.mp3",1)));
            v.actions.get("completed").doClick(0);assertEquals(1,v.history.getModel().getSize());
            assertFalse(v.actions.get("retry").isVisible());v.actions.get("failed_tab").doClick(0);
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
            v.catalogVerified(java.time.LocalDate.of(2026,12,27).atStartOfDay(WindowsCatalog.ZONE).toInstant().toEpochMilli());
            assertEquals(WindowsView.tr("catalog","27/12/2026"),v.catalogDate.getText());
            assertEquals(v.version.getText(),v.catalogDate.getText());
            for(int[] size:new int[][]{{960,580},{1280,720},{1366,768},{1920,1080}}){
                v.setSize(size[0],size[1]);
                for(String key:new String[]{"home","search","settings","library","journal","sources","search"}){
                    v.showScreen(key);if(key.equals("search"))v.mode(!v.dates);layout(v);layout(v);
                    if(key.equals("library")){
                        v.libraryFiles(paths);v.markCopies(copies);
                        assertTrue(v.copiesOnly.isVisible());
                        v.copiesOnly.doClick(0);
                        assertEquals(copies.size(),v.library.getModel().getSize());
                        v.libraryQuery.setText("missing-search-value");
                        assertEquals(0,v.library.getModel().getSize());
                        v.libraryQuery.setText("");
                        v.markCopies(java.util.Map.of());
                        assertFalse(v.copiesOnly.isSelected());
                        assertFalse(v.copiesOnly.isVisible());
                        assertEquals(paths.length,v.library.getModel().getSize());
                        v.markCopies(copies);
                        v.library.setSelectedIndex(0);assertFalse(v.actions.get("recycle_copy").isVisible());
                        v.library.setSelectedIndex(1);assertTrue(v.actions.get("recycle_copy").isVisible());
                        v.markCopies(java.util.Map.of());assertFalse(v.actions.get("recycle_copy").isVisible());
                        v.markCopies(copies);layout(v);layout(v);
                        assertTrue(v.actions.get("recycle_copy").getWidth()>=v.actions.get("recycle_copy").getPreferredSize().width);
                    }
                    if(key.equals("settings")){
                        for(String item:java.util.List.of("schedule","storage","filtering","reference_section","archive_options","quota","appearance","computer","guide","catalog_options")){
                            v.actions.get(item).doClick(0);layout(v);
                            assertTrue(v.actions.get(item).isVisible());assertEquals(WindowsView.ACTIVE,v.actions.get(item).getBackground());
                            if(item.equals("schedule")){
                                var before=WindowsView.day(v.updateFrom);
                                v.fixedStart.setSelected(true);v.hebrewDates.setSelected(true);
                                assertTrue(v.updateHebrew.getParent().isVisible());
                                assertEquals(before,WindowsView.day(v.updateFrom));
                                v.hebrewDates.setSelected(false);
                                assertTrue(v.updateFrom.getParent().isVisible());
                                v.fixedStart.setSelected(false);assertTrue(v.days.getParent().isVisible());
                            }
                            if(item.equals("storage"))v.months.setSelectedIndex(2);
                            {
                                v.schedule(new WindowsSchedule(1,0,0,60));
                                v.weekdays[0].doClick(0);
                                assertTrue(v.weekdays[0].isSelected());
                                var plan=new WindowsSchedule(63,33,88,120);
                                v.schedule(plan);
                                assertEquals(plan,v.schedule());
                                layout(v);
                                var choice=item.equals("storage")?v.months:v.period;
                                if(item.equals("schedule")||item.equals("storage"))assertTrue(choice.getWidth()>=choice.getPreferredSize().width);
                                BufferedImage screen=new BufferedImage(size[0],size[1],BufferedImage.TYPE_INT_RGB);
                                Graphics2D pen=screen.createGraphics();v.printAll(pen);pen.dispose();
                                try{
                                    Path path=Files.createDirectories(Path.of("build","screens"));
                                    javax.imageio.ImageIO.write(screen,"PNG",path.resolve(item+size[0]+".png").toFile());
                                }catch(Exception e){throw new IllegalStateException(e);}
                            }
                            v.openSection("schedule");layout(v);
                        }
                    }
                    if(key.equals("search")&&!v.dates){
                        v.showSaved(java.util.List.of("ניגון","ניגון (2)"));layout(v);layout(v);
                        assertTrue(v.savedDetails.isVisible());assertEquals("ניגון",v.savedLists.getSelectedValue());
                        for(String name:new String[]{"rename","remove","open"})assertTrue(name,v.actions.get(name).getWidth()>=v.actions.get(name).getPreferredSize().width);
                        assertTrue(SwingUtilities.isDescendingFrom(v.actions.get("save"),(Container)v.saveBar.getComponent(0)));
                        assertTrue(SwingUtilities.isDescendingFrom(v.actions.get("saved"),(Container)v.saveBar.getComponent(1)));
                        var renderer=v.savedLists.getCellRenderer().getListCellRendererComponent(v.savedLists,"ניגון",0,true,true);
                        assertEquals(SwingConstants.CENTER,((JLabel)renderer).getHorizontalAlignment());
                        assertEquals("open",v.savedLists.getInputMap().get(KeyStroke.getKeyStroke("ENTER")));
                        try{
                            BufferedImage card=new BufferedImage(v.saveBar.getWidth(),v.saveBar.getHeight(),BufferedImage.TYPE_INT_RGB);
                            Graphics2D canvas=card.createGraphics();
                            try{v.saveBar.printAll(canvas);}finally{canvas.dispose();}
                            javax.imageio.ImageIO.write(card,"PNG",Path.of("build","screens","saved"+size[0]+".png").toFile());
                        }catch(Exception e){throw new IllegalStateException(e);}
                        // This whole test runs on the EDT. Apply the deferred scroll after layout.
                        v.revealSaved();layout(v);
                        assertTrue(v.savedLists.getVisibleRect().toString(),
                                v.savedLists.getVisibleRect().height>=2*v.savedLists.getFixedCellHeight());
                        var remove=v.actions.get("remove");
                        assertTrue(SwingUtilities.convertRectangle(remove.getParent(),remove.getBounds(),v.saveBar).getMaxY()<=v.saveBar.getHeight());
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
    @Test public void hebrewSelectionClampsShortMonthsAndPreservesDayWhenSwitching() throws Exception {
        SwingUtilities.invokeAndWait(()->{
            var view=new WindowsView();
            view.showScreen("search");view.mode(true);
            view.hebrewDates.setSelected(true);
            for(int width:new int[]{960,1280,1366,1920}){
                view.setSize(width,width==960?600:768);layout(view);layout(view);
                BufferedImage image=new BufferedImage(width,view.getHeight(),BufferedImage.TYPE_INT_RGB);
                Graphics2D g=image.createGraphics();view.printAll(g);g.dispose();
                try{
                    Path out=Files.createDirectories(Path.of("build","screens"));
                    javax.imageio.ImageIO.write(image,"PNG",out.resolve("hebrew"+width+".png").toFile());
                }catch(Exception ex){throw new IllegalStateException(ex);}
                assertTrue(view.fromHebrew.month.getWidth()>=65);
            }
            var p=view.fromHebrew;
            for(int i=0;i<p.month.getItemCount()-1;i++){
                p.month.setSelectedIndex(i);
                if(p.number.getItemCount()!=30)continue;
                p.number.setSelectedIndex(29);
                p.month.setSelectedIndex(i+1);
                if(p.number.getItemCount()!=29)continue;
                assertEquals(28,p.number.getSelectedIndex());
                var selected=WindowsView.day(view.from);
                assertEquals(p.starts.get(i+1)+28,selected.toEpochDay());
                view.hebrewDates.setSelected(false);
                assertEquals(selected,WindowsView.day(view.from));
                return;
            }
            fail();
        });
    }
}
