package com.musicupdater.app;

import javax.swing.*;
import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.nio.channels.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.prefs.Preferences;
import static com.musicupdater.app.WindowsView.tr;
import static com.musicupdater.app.WindowsCatalog.Track;

public final class WindowsApp {
    private final WindowsView view=new WindowsView();
    private final Preferences prefs=Preferences.userRoot().node("MusicUpdater/Windows");
    private final WindowsCatalog catalog;
    private final WindowsLibrary library;
    private final WindowsReferences references;
    private volatile boolean compareBytes=true,hasReferences;
    private final AtomicBoolean stopReferences=new AtomicBoolean();
    private final WindowsDestination.Trigger reconnect=new WindowsDestination.Trigger();
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"music-updater-io");t.setDaemon(true);return t;
    });
    private final ExecutorService scanner=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"folder-scan");t.setDaemon(true);return t;
    });
    private final AtomicBoolean stopScan=new AtomicBoolean();
    private final AtomicLong revision=new AtomicLong();
    private final ExecutorService copies=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"library-copies");t.setDaemon(true);return t;
    });
    private volatile List<String> scannedFiles=List.of();
    private final AtomicBoolean running=new AtomicBoolean(),cancel=new AtomicBoolean();
    private volatile WindowsDestination dest;
    private volatile boolean automatic;
    private volatile long nextCheck;
    private volatile WindowsSchedule timetable;
    private volatile boolean dailyCatalog;
    private volatile long lastCatalogCheck,retryCatalogAfter;
    private volatile WindowsMonths months=WindowsMonths.NONE;
    private volatile boolean inWindow;
    private final JFrame frame=new JFrame(tr("app"));
    private final FileChannel lockFile;
    private List<Track> home=List.of(),search=List.of();
    private volatile WindowsLimits limits=WindowsLimits.DEFAULT;
    private String searchName="";
    private record Options(Set<String> sources,boolean grouped,int days,LocalDate from,boolean exact,boolean smaller,String preferred,boolean archives,boolean unpack,boolean removeZip){}
    private volatile Options settings;
    private TrayIcon tray;
    private WindowsApp(Path dir,boolean startup)throws Exception{
        Files.createDirectories(dir);
        lockFile=FileChannel.open(dir.resolve("running.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        if(lockFile.tryLock()==null)throw new IOException("Already running");
        catalog=new WindowsCatalog(dir);library=new WindowsLibrary(dir);references=new WindowsReferences(dir);
        var icon=new ImageIcon(Objects.requireNonNull(getClass().getResource("/brand-logo.png"))).getImage();
        frame.setIconImage(icon);frame.setContentPane(view);frame.setMinimumSize(new Dimension(980,620));
        Rectangle usable=GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        frame.setSize(Math.min(1240,usable.width),Math.min(800,usable.height));frame.setLocationRelativeTo(null);
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new java.awt.event.WindowAdapter(){
            public void windowClosing(java.awt.event.WindowEvent e){
                if(automatic&&tray!=null)frame.setVisible(false);else quit();
            }
        });
        setupTray(icon);loadSettings();bind();scanner.execute(this::referenceCount);
        if(!startup||tray==null)frame.setVisible(true);
        // ScheduledExecutor suppresses all subsequent ticks after an uncaught
        // exception, including the next volume reconnect event.
        worker.scheduleWithFixedDelay(()->{
            try{tick();}catch(RuntimeException failed){status("error");}
        },5,5,TimeUnit.SECONDS);
        String launcher=System.getProperty("jpackage.app-path");
        if(launcher!=null&&catalog.snapshot()==null){
            worker.execute(()->{
                status("loading");
                try{
                    catalog.bundled(Path.of(launcher).resolveSibling("catalog"));
                    recent(false);
                }catch(Exception e){status(WindowsNetwork.problem(e,"catalog_error"));}
            });
        }
        if(automatic){
            autoUpdate();
            if(!inWindow&&catalog.snapshot()!=null)run(()->{
                recent(false);
                if(automatic&&!inWindow)status("waiting_schedule");
            });
        }else refresh(catalog.snapshot()==null);
    }
    private void setupTray(Image image){
        if(!SystemTray.isSupported())return;
        try{
            PopupMenu menu=new PopupMenu();
            MenuItem open=new MenuItem(tr("open")),exit=new MenuItem(tr("exit"));
            open.addActionListener(e->reveal());exit.addActionListener(e->quit());
            menu.add(open);menu.add(exit);
            TrayIcon t=new TrayIcon(image,tr("app"),menu);
            t.setImageAutoSize(true);t.addActionListener(e->reveal());SystemTray.getSystemTray().add(t);tray=t;
        }catch(AWTException ignored){tray=null;}
    }
    private void reveal(){frame.setVisible(true);frame.setExtendedState(JFrame.NORMAL);frame.toFront();}
    private void quit(){
        revision.incrementAndGet();copies.shutdownNow();stopScan.set(true);stopReferences.set(true);scanner.shutdownNow();cancel.set(true);worker.shutdownNow();
        if(tray!=null)SystemTray.getSystemTray().remove(tray);
        frame.dispose();
        new Thread(()->{try{worker.awaitTermination(25,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}System.exit(0);}).start();
    }
    private void loadSettings(){
        String id=prefs.get("volume","");
        if(!id.isBlank()){
            dest=new WindowsDestination(id,prefs.get("relative",""));
            folder(prefs.get("path",""));
        }
        var snapshot=catalog.snapshot();
        if(snapshot!=null)view.catalogVerified(snapshot.verified());
        dailyCatalog=prefs.getBoolean("dailyCatalog",false);
        lastCatalogCheck=prefs.getLong("lastCatalogCheck",0);
        view.dailyCatalog.setSelected(dailyCatalog);
        months=WindowsMonths.load(prefs.get("months","NONE"));
        view.months.setSelectedIndex(months.ordinal());
        view.auto.setSelected(dest!=null&&prefs.getBoolean("auto",false));
        view.startup.setSelected(prefs.getBoolean("startup",false));
        try{
            limits=new WindowsLimits(prefs.getInt("dailyMb",0),prefs.getInt("monthlyMb",0),prefs.getInt("resetDay",1),
                prefs.getInt("maximumMb",0),prefs.getInt("deferMb",0),Arrays.asList(prefs.get("excluded","").split(",")));
        }catch(IllegalArgumentException invalid){status("invalid_limits");}
        view.limits(limits);
        view.priority(prefs.get("preferred","no_preference"));
        view.exactGroups.setSelected(prefs.getBoolean("exactGroups",false));
        view.preferSmaller.setSelected(prefs.getBoolean("preferSmaller",false));
        view.hebrewDates.setSelected(prefs.getBoolean("hebrewDates",false));
        view.density.setSelectedIndex(Math.max(0,Math.min(2,prefs.getInt("density",1))));
        compareBytes=prefs.getBoolean("compareBytes",true);view.compareBytes.setSelected(compareBytes);
        view.archives.setSelected(prefs.getBoolean("archives",false));
        view.unpack.setSelected(prefs.getBoolean("unpack",false));
        view.removeZip.setSelected(prefs.getBoolean("removeZip",false));
        view.archiveControls();
        view.filter.setSelected(prefs.getBoolean("filter",true));
        timetable=new WindowsSchedule(prefs.getInt("weekdays",127),prefs.getInt("startSlot",0),
                prefs.getInt("endSlot",0),prefs.getInt("interval",60));
        view.schedule(timetable);
        int startDay=prefs.getInt("updateFrom",0);
        view.updateFrom.setValue(java.util.Date.from((startDay>0?LocalDate.ofEpochDay(startDay-1L):LocalDate.now(WindowsCatalog.ZONE)).atStartOfDay(ZoneId.systemDefault()).toInstant()));
        view.fixedStart.setSelected(startDay>0);
        view.days.setValue(Math.max(0,Math.min(365,prefs.getInt("days",1))));
        view.sources.forEach((k,b)->b.setSelected(prefs.getBoolean(k,true)));options();
    }
    private void folder(String path){
        view.actions.get("choose").setText(tr("replace_folder"));
        view.folder.setToolTipText(path);
        view.folder.setText(path.length()>39?"…"+path.substring(path.length()-38):path);
    }
    private void options(){
        Set<String> sources=new LinkedHashSet<>();
        view.sources.forEach((k,b)->{prefs.putBoolean(k,b.isSelected());if(b.isSelected())sources.add(k);});
        settings=new Options(Set.copyOf(sources),view.filter.isSelected(),(int)view.days.getValue(),view.fixedStart.isSelected()?WindowsView.day(view.updateFrom):null,
                view.exactGroups.isSelected(),view.preferSmaller.isSelected(),view.priority(),
                view.archives.isSelected(),view.unpack.isSelected(),view.removeZip.isSelected());
        prefs.putInt("updateFrom",settings.from==null?0:(int)settings.from.toEpochDay()+1);
        prefs.putBoolean("archives",settings.archives);prefs.putBoolean("unpack",settings.unpack);
        prefs.putBoolean("removeZip",settings.removeZip);
        prefs.putBoolean("preferSmaller",settings.smaller);prefs.putBoolean("exactGroups",settings.exact);
        prefs.put("preferred",settings.preferred);
        automatic=view.auto.isSelected();
        view.automatic(automatic);
        if(automatic&&!timetable.allows(LocalDateTime.now()))showWindow(false);
        if(!automatic&&view.status.getText().equals(tr("waiting_schedule")))view.status.setText(" ");
        prefs.putBoolean("auto",automatic);
        prefs.putBoolean("filter",settings.grouped);prefs.putInt("days",settings.days);
        if(!automatic)reconnect.cancel();
    }
    private void play(Track track){
        if(track.archive()){status("archive_play");return;}
        run(()->{
            Path local=library.playableCopy(track);
            if(local==null){
                if(hasReferences)local=references.match(track,catalog.snapshot()==null?null:catalog.snapshot().db(),compareBytes,cancel::get);
                if(!WindowsDownloads.playable(local,track)){status("play_cache");local=WindowsDownloads.preview(track,cancel::get);}
            }
            if(cancel.get()){status("stopped");return;}
            try{Desktop.getDesktop().open(local.toFile());status("play_local");}
            catch(IOException|UnsupportedOperationException unavailable){status("play_error");}
        });
    }
    private void showUsage(){
        try{
            var usage=library.usage(limits,LocalDate.now(WindowsCatalog.ZONE));
            ui(()->view.usageLine.setText(tr("usage_line",usage.today()/(double)WindowsLimits.MB,usage.month()/(double)WindowsLimits.MB)));
        }catch(java.sql.SQLException e){status("first_error");}
    }
    private void applyLimits(boolean quota){
        try{
            limits=view.limits(quota,limits);
            prefs.putInt("dailyMb",limits.daily());prefs.putInt("monthlyMb",limits.monthly());prefs.putInt("resetDay",limits.reset());
            prefs.putInt("maximumMb",limits.maximum());prefs.putInt("deferMb",limits.defer());prefs.put("excluded",String.join(",",limits.words()));
            worker.execute(this::showUsage);status("limits_saved");
            if(!quota&&catalog.snapshot()!=null&&!running.get())refresh(false);
        }catch(IllegalArgumentException invalid){status("invalid_limits");}
    }
    private Path sourceSnapshot;
    private void updateSources(){
        try{
            var current=catalog.snapshot();
            if(current==null){status("no_catalog");return;}
            if(current.db().equals(sourceSnapshot))return;
            var data=WindowsCatalog.overview(current.db());
            sourceSnapshot=current.db();
            ui(()->view.showSources(data));
        }catch(Exception failed){status("catalog_error");}
    }
    private boolean applyingBackup;
    private void backup(boolean lists,boolean restore){
        if(running.get()){status("wait");return;}
        String title=(restore?"import_":"export_")+(lists?"lists":"settings");
        Path file;
        if(restore){
            FileDialog pick=new FileDialog(frame,tr(title),FileDialog.LOAD);
            pick.setFile("*.mub");
            try{
                pick.setVisible(true);
                if(pick.getFile()==null)return;
                file=Path.of(pick.getDirectory(),pick.getFile());
            }finally{pick.dispose();}
            if(!WindowsDialogs.confirm(frame,title,tr(lists?"confirm_lists":"confirm_settings")))return;
        }else{
            Path folder=WindowsDialogs.folder(frame,title);
            if(folder==null)return;
            file=folder.resolve("MusicUpdater-"+(lists?"lists-":"settings-")+
                    LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))+".mub");
        }
        run(()->{
            try{
                if(!restore){
                    WindowsBackup.export(file,lists,prefs,library);status("backup_saved",file.getFileName());return;
                }
                WindowsBackup.restore(file,lists,prefs,library,lists?catalog.snapshot().db():null);
                if(lists){
                    var names=library.names();
                    ui(()->{if(view.savedDetails.isVisible())view.showSaved(names);});
                }else{
                    SwingUtilities.invokeAndWait(()->{
                        applyingBackup=true;
                        try{loadSettings();}finally{applyingBackup=false;}
                    });
                    if(catalog.snapshot()!=null)recent(false);
                    showUsage();
                }
                status("backup_imported");
            }catch(Exception ex){status(lists&&restore?"lists_import_error":"backup_error");}
        });
    }
    private void referenceCount(){
        try{
            long count=references.count();hasReferences=count>0;
            ui(()->view.referenceStatus.setText(tr("reference_count",count)));
        }catch(Exception io){status("scan_failed");}
    }
    private void indexFolder(){
        Path root=WindowsDialogs.folder(frame,"scan_reference");
        if(root==null)return;
        stopReferences.set(false);view.referenceBusy(true);
        scanner.execute(()->{
            try{
                var entries=new ArrayList<WindowsCopies.Stamp>();
                var result=WindowsFolderScan.scan(root,stopReferences::get,n->ui(()->view.referenceStatus.setText(tr("scanning",n))),entries::add);
                references.add(entries);referenceCount();
                status(result.stopped()?"scan_partial":"scan_complete",entries.size(),result.inaccessible());
            }catch(Exception failure){status("scan_failed");referenceCount();}
            finally{ui(()->view.referenceBusy(false));}
        });
    }
    private void bind(){
        view.trackAction=(track,key)->{
            if(key.equals("play"))play(track);
            else if(view.screen.equals("journal")){
                if(dest==null){status("no_folder");return;}
                run(()->download(List.of(track),false,true));
            }else manual(List.of(track));
        };
        var a=view.actions;
        view.order.addActionListener(e->{
            if(!view.screen.equals("search"))return;
            var selected=new HashSet<String>();
            for(int row:view.results.getSelectedRows())selected.add(view.rows.tracks.get(row).key());
            display(search);
            for(int i=0;i<view.rows.tracks.size();i++)
                if(selected.contains(view.rows.tracks.get(i).key()))view.results.addRowSelectionInterval(i,i);
        });
        a.get("export_settings").addActionListener(e->backup(false,false));
        a.get("export_lists").addActionListener(e->backup(true,false));
        a.get("import_settings").addActionListener(e->backup(false,true));
        a.get("import_lists").addActionListener(e->backup(true,true));
        a.get("scan_reference").addActionListener(e->indexFolder());
        a.get("stop_reference").addActionListener(e->stopReferences.set(true));
        a.get("clear_reference").addActionListener(e->{
            if(WindowsDialogs.confirm(frame,"clear_reference",tr("confirm_clear_reference")))
                scanner.execute(()->{try{references.clear();referenceCount();}catch(Exception io){status("error");}});
        });
        view.compareBytes.addActionListener(e->{compareBytes=view.compareBytes.isSelected();prefs.putBoolean("compareBytes",compareBytes);});
        a.get("apply_filters").addActionListener(e->applyLimits(false));
        a.get("apply_quota").addActionListener(e->applyLimits(true));
        a.get("settings").addActionListener(e->worker.execute(this::showUsage));
        a.get("sources").addActionListener(e->worker.execute(this::updateSources));
        a.get("home").addActionListener(e->display(home));
        a.get("search").addActionListener(e->display(search));
        a.get("journal").addActionListener(e->{
            view.failures(List.of());worker.execute(this::reloadFailures);
        });
        a.get("play_history").addActionListener(e->{
            var row=view.history.getSelectedValue();
            if(row!=null)openFile(row.path(),true);
        });
        a.get("retry").addActionListener(e->{
            var selected=Arrays.stream(view.results.getSelectedRows()).mapToObj(view.rows.tracks::get).toList();
            if(selected.isEmpty()){status("not_selected");return;}
            if(dest==null){status("no_folder");return;}
            run(()->download(selected,false,true));
        });
        a.get("library").addActionListener(e->scanner.execute(this::refreshLibrary));
        a.get("scan_folder").addActionListener(e->chooseLibrary());
        a.get("stop_scan").addActionListener(e->stopScan.set(true));
        a.get("detach_folder").addActionListener(e->{
            clearCopies();scannedFiles=List.of();view.scanning(false,false);
            view.scanInfo.setText(tr("scan_help"));view.scanInfo.setToolTipText(null);
            scanner.execute(this::refreshLibrary);
        });
        a.get("open_folder").addActionListener(e->openLibraryFile(false));
        a.get("recycle_copy").addActionListener(e->recycleCopy());
        a.get("play_file").addActionListener(e->openLibraryFile(true));
        a.get("auto_toggle").addActionListener(e->view.auto.doClick());
        a.get("update_now").addActionListener(e->{
            if(dest==null){selectFolder(this::updateNow);return;}
            updateNow();
        });
        view.dailyCatalog.addActionListener(e->{
            dailyCatalog=view.dailyCatalog.isSelected();prefs.putBoolean("dailyCatalog",dailyCatalog);
            retryCatalogAfter=0;
        });
        a.get("check_catalog").addActionListener(e->refresh(true));
        a.get("desktop_check").addActionListener(e->run(()->{
            try{
                int latest=WindowsUpdates.check(cancel::get);
                if(cancel.get()){status("stopped");return;}
                if(latest<=WindowsUpdates.installed()){status("desktop_current");return;}
                ui(()->{
                    if(WindowsDialogs.confirm(frame,"desktop_check",tr("desktop_available",latest))){
                        worker.execute(()->{
                            try{Desktop.getDesktop().browse(WindowsUpdates.release(latest));}
                            catch(Exception failed){status("desktop_open_failed");}
                        });
                    }
                });
            }catch(Exception ex){status(cancel.get()?"stopped":"desktop_check_failed");}
        }));
        a.get("refresh").addActionListener(e->refresh(true));
        a.get("find").addActionListener(e->find());
        a.get("save").addActionListener(e->{
            if(search.isEmpty()){status("empty");return;}
            String name=WindowsDialogs.inputName(frame,"save","name",searchName);
            if(name==null||name.isBlank())return;
            List<Track> snapshot=List.copyOf(view.rows.tracks);
            boolean expanded=view.savedDetails.isVisible();
            run(()->{status("list_saved",library.save(name,snapshot));if(expanded)reloadLists();});
        });
        a.get("saved").addActionListener(e->{
            if(view.savedDetails.isVisible()){view.showSaved(List.of());return;}
            run(this::reloadLists);
        });
        a.get("open").addActionListener(e->{
            String name=view.savedLists.getSelectedValue();
            if(name==null)return;
            run(()->{
                var saved=library.open(name);
                ui(()->{searchName=name;search=saved;view.order.setSelectedIndex(0);view.showSaved(List.of());if(view.screen.equals("search"))display(saved);});
            });
        });
        a.get("rename").addActionListener(e->{
            String current=view.savedLists.getSelectedValue();
            if(current==null)return;
            String name=WindowsDialogs.inputName(frame,"rename","name",current);
            if(name!=null&&!name.isBlank())run(()->{String saved=library.rename(current,name);reloadLists();
                ui(()->view.savedLists.setSelectedValue(saved,true));});
        });
        a.get("remove").addActionListener(e->{
            String name=view.savedLists.getSelectedValue();
            if(name!=null&&WindowsDialogs.confirm(frame,"remove",tr("confirm",name)))
                run(()->{library.remove(name);reloadLists();});
        });
        a.get("stop").addActionListener(e->cancel.set(true));
        a.get("all").addActionListener(e->manual(view.rows.tracks));
        a.get("select").addActionListener(e->manual(Arrays.stream(view.results.getSelectedRows()).mapToObj(view.rows.tracks::get).toList()));
        a.get("choose").addActionListener(e->selectFolder());
        for(var day:view.weekdays)day.addActionListener(e->{
            if(Arrays.stream(view.weekdays).anyMatch(AbstractButton::isSelected))saveSchedule();
        });
        for(var field:List.of(view.startAt,view.endAt,view.period))field.addActionListener(e->saveSchedule());
        view.months.addActionListener(e->{
            months=WindowsMonths.values()[view.months.getSelectedIndex()];
            prefs.put("months",months.name());
        });
        view.density.addActionListener(e->prefs.putInt("density",view.density.getSelectedIndex()));
        view.hebrewDates.addActionListener(e->prefs.putBoolean("hebrewDates",view.hebrewDates.isSelected()));
        view.exactGroups.addActionListener(e->options());view.preferSmaller.addActionListener(e->options());
        for(var rank:view.ranks)rank.addActionListener(e->{
            if(!applyingBackup&&!view.ranking)SwingUtilities.invokeLater(this::options);
        });
        view.days.addChangeListener(e->{if(!applyingBackup)options();});
        view.fixedStart.addActionListener(e->options());
        view.updateFrom.addChangeListener(e->{if(!applyingBackup)options();});
        for(var toggle:List.of(view.archives,view.unpack,view.removeZip)){
            toggle.addActionListener(e->{view.archiveControls();options();});
        }
        view.filter.addActionListener(e->options());
        view.sources.values().forEach(b->b.addActionListener(e->options()));
        view.auto.addActionListener(e->{
            if(view.auto.isSelected()&&dest==null){
                view.auto.setSelected(false);
                selectFolder(()->{view.auto.setSelected(true);options();autoUpdate();});
                return;
            }
            options();if(automatic)autoUpdate();
        });
        view.startup.addActionListener(e->{
            boolean selected=view.startup.isSelected();
            view.startup.setEnabled(false);
            worker.execute(()->{
                try{WindowsDestination.startup(selected);prefs.putBoolean("startup",selected);}
                catch(Exception failure){ui(()->view.startup.setSelected(!selected));status("startup_failed");}
                finally{ui(()->view.startup.setEnabled(true));}
            });
        });
    }
    private void refreshLibrary(){
        try{
            String[] paths=WindowsFolderScan.combine(library.completed().stream().map(WindowsLibrary.Entry::path).toList(),scannedFiles);
            ui(()->view.libraryFiles(paths));
        }catch(Exception failure){status("error");}
    }
    private void clearCopies(){
        revision.incrementAndGet();
        view.markCopies(Map.of());
    }
    private void checkCopies(List<WindowsCopies.Stamp> scanned){
        clearCopies();
        long id=revision.get();
        var files=scannedFiles;
        if(files.size()<2)return;
        copies.execute(()->{
            var found=scanned==null?WindowsCopies.find(files,()->revision.get()!=id)
                    :WindowsCopies.findScanned(scanned,()->revision.get()!=id);
            ui(()->{if(id==revision.get())view.markCopies(found);});
        });
    }
    private void recycleCopy(){
        String path=view.library.getSelectedValue();
        if(path==null)return;
        var pair=view.duplicates.get(path);
        if(pair==null)return;
        if(!Desktop.isDesktopSupported()||!Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)){
            status("trash_failed");return;
        }
        long id=revision.get();
        if(!WindowsDialogs.confirm(frame,"recycle_copy",tr("confirm_copy",path,pair.keep().path())))return;
        if(id!=revision.get())return;
        clearCopies();
        long request=revision.get();
        scanner.execute(()->{
            try{
                if(pair.recycle(f->Desktop.getDesktop().moveToTrash(f),()->revision.get()!=request)){
                    scannedFiles=scannedFiles.stream().filter(p->!p.equals(path)).toList();
                    refreshLibrary();
                    status("trashed");
                }else status("trash_failed");
            }catch(Exception ex){status("trash_failed");}
            finally{ui(()->{if(request==revision.get())checkCopies(null);});}
        });
    }
    private void openLibraryFile(boolean play){
        openFile(view.library.getSelectedValue(),play);
    }
    private void openFile(String value,boolean play){
        if(value==null)return;
        run(()->{
            Path file=Path.of(value);
            if(file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")&&Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                Desktop.getDesktop().open(file.getParent().toFile());return;
            }
            if(!WindowsFolderScan.audioName(file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                status("missing_file");return;
            }
            Desktop.getDesktop().open((play?file:file.getParent()).toFile());
        });
    }
    private void chooseLibrary(){
        Path root=WindowsDialogs.folder(frame,"scan_folder");
        if(root==null)return;
        clearCopies();stopScan.set(false);view.scanning(true,false);view.scanInfo.setText(tr("scanning",0));
        scanner.execute(()->{
            try{
                var scanned=new java.util.ArrayList<WindowsCopies.Stamp>();
                var result=WindowsFolderScan.scan(root,stopScan::get,
                        n->ui(()->view.scanInfo.setText(tr("scanning",n))),scanned::add);
                scannedFiles=result.paths();
                refreshLibrary();
                ui(()->checkCopies(scanned));
                ui(()->{
                    view.scanInfo.setToolTipText(root.toString());
                    view.scanInfo.setText(tr(result.stopped()?"scan_partial":"scan_complete",result.paths().size(),result.inaccessible())+" · "+root);
                });
            }catch(IOException|SecurityException failure){
                ui(()->view.scanInfo.setText(tr("scan_failed")));
            }finally{ui(()->view.scanning(false,!scannedFiles.isEmpty()));}
        });
    }
    private void reloadLists()throws Exception{
        List<String> names=library.names();
        ui(()->view.showSaved(names));
        if(names.isEmpty())status("no_saved");
    }
    private void updateNow(){
        run(()->{
            List<Track> fresh=recent(true);
            if(!cancel.get())download(fresh,false);
        });
    }
    private void selectFolder(){selectFolder(null);}
    private void selectFolder(Runnable after){
        if(after!=null&&!WindowsDialogs.confirm(frame,"choose",tr("choose_help")))return;
        if(running.get()){status("wait");return;}
        Path p=WindowsDialogs.folder(frame,"choose");
        if(p==null)return;
        run(()->{
            var target=WindowsDestination.choose(p,WindowsDestination.SYSTEM);
            prefs.put("volume",target.volume());prefs.put("relative",target.relative());prefs.put("path",p.toString());
            dest=target;reconnect.cancel();
            ui(()->folder(p.toString()));
            // Queue after the current worker has released the busy flag.
            if(after!=null)worker.execute(()->ui(after));
        });
    }
    private void find(){
        if(catalog.snapshot()==null){status("no_catalog");return;}
        String name=view.dates?"":view.query.getText().trim();
        try{view.from.commitEdit();view.to.commitEdit();}catch(java.text.ParseException invalid){status("invalid");return;}
        LocalDate from=view.dates?WindowsView.day(view.from):null,to=view.dates?WindowsView.day(view.to):null;
        if(from==null&&WindowsCatalog.normalize(name).isEmpty()||from!=null&&to.isBefore(from)||name.length()>256){status("invalid");return;}
        Options o=settings;
        if(o.sources.isEmpty()){status("select_source");return;}
        run(()->{
            status("loading");
            var rows=query(o,name,from,to);
            ui(()->{searchName=from==null?name:WindowsMonths.date(from,view.hebrewDates.isSelected())+" - "+WindowsMonths.date(to,view.hebrewDates.isSelected());search=rows;if(view.screen.equals("search"))display(rows);});
        });
    }
    private List<Track> query(Options o,String name,LocalDate from,LocalDate to)throws Exception{
        return WindowsCatalog.search(catalog.snapshot().db(),name,from,to,o.sources,o.grouped,o.exact,o.smaller,o.preferred,null,o.archives,cancel::get);
    }
    private void display(List<Track> result){
        view.rows.tracks=view.screen.equals("search")
                ?WindowsCatalog.Order.values()[view.order.getSelectedIndex()].apply(result):result;view.rows.fireTableDataChanged();
        view.counter.setText(tr("count",result.size()));view.status.setText(result.isEmpty()?tr("empty"):" ");
    }
    private List<Track> recent(boolean online)throws Exception{
        String problem=null;
        if(online){
            status("refreshing");
            retryCatalogAfter=System.currentTimeMillis()+TimeUnit.HOURS.toMillis(1);
            try{
                boolean changed=catalog.refresh(cancel::get);
                lastCatalogCheck=System.currentTimeMillis();prefs.putLong("lastCatalogCheck",lastCatalogCheck);
                ui(()->{if(view.screen.equals("settings"))view.status.setText(tr(changed?"catalog_changed":"catalog_current"));});
            }
            catch(Exception failure){if(cancel.get())throw new InterruptedIOException();problem=WindowsNetwork.problem(failure,"catalog_error");}
        }
        var snap=catalog.snapshot();
        if(snap==null){status(problem==null?"no_catalog":problem);return List.of();}
        ui(()->{view.catalogVerified(snap.verified());if(view.screen.equals("sources"))worker.execute(this::updateSources);});
        Options o=settings;
        LocalDate today=LocalDate.now(WindowsCatalog.ZONE);
        WindowsLimits rules=limits;
        LocalDate start=o.from==null?today.minusDays(o.days):o.from;
        var rows=start.isAfter(today)?List.<Track>of():rules.prioritize(WindowsCatalog.search(snap.db(),"",start,today,
                o.sources,o.grouped,o.exact,o.smaller,o.preferred,rules,o.archives,cancel::get));
        ui(()->{home=rows;if(view.screen.equals("home"))display(rows);});
        if(problem!=null)status(problem);
        return rows;
    }
    private void refresh(boolean online){run(()->recent(online));}
    private void manual(List<Track> items){
        if(items.isEmpty()){status("not_selected");return;}
        if(dest==null){status("no_folder");return;}
        run(()->download(items,false));
    }
    private void reloadFailures(){
        try{

            var list=library.failures();
            var events=library.completed();
            ui(()->{if(view.screen.equals("journal")){
                view.completed(events);view.failures(list);
            }});
        }catch(java.sql.SQLException e){status("first_error");}
    }
    private void download(List<Track> rows,boolean auto)throws Exception{download(rows,auto,false);}
    private void download(List<Track> rows,boolean auto,boolean retry)throws Exception{
        try{transfer(rows,auto,retry);}finally{ui(()->{if(view.screen.equals("journal"))worker.execute(this::reloadFailures);
            if(view.screen.equals("library"))scanner.execute(this::refreshLibrary);});}
    }
    private void transfer(List<Track> rows,boolean auto,boolean retry)throws Exception{
        WindowsDestination target=dest;
        if(rows.isEmpty()||target==null)return;
        String networkProblem=null;
        int saved=0,failed=0,skipped=0,position=0;
        WindowsMonths layout=months;
        Set<String> known=new HashSet<>(library.downloaded().keySet());
        Options initial=settings;
        Map<Long,List<Path>> albums=initial.grouped?library.extracted():Map.of();
        if(initial.grouped&&initial.archives&&initial.unpack&&rows.stream().anyMatch(Track::archive)){
            rows=new ArrayList<>(rows);
            rows.sort(Comparator.comparing(track->!track.archive()));
        }
        for(Track t:rows){
            if(cancel.get()||auto&&!automatic){status("stopped");return;}
            if(auto&&!timetable.allows(LocalDateTime.now())){
                nextCheck=System.nanoTime();
                showWindow(false);
                status("waiting_schedule");return;
            }
            position++;
            if(!retry&&(auto||settings.grouped)&&known.contains(t.key())){skipped++;continue;}
            if(target.locate(WindowsDestination.SYSTEM).isEmpty()){
                if(auto&&automatic)reconnect.missed();
                status(auto?"waiting":"unavailable");return;
            }
            Options current=settings;
            if(t.archive()&&!current.archives){skipped++;if(rows.size()==1){status("archive_disabled");return;}continue;}
            boolean compare=!t.archive()&&settings.grouped&&hasReferences;
            if(compare&&references.match(t,catalog.snapshot()==null?null:catalog.snapshot().db(),compareBytes,cancel::get)!=null){skipped++;continue;}
            WindowsLimits policy=limits;
            long allowance=policy.daily()==0&&policy.monthly()==0?Long.MAX_VALUE:
                    policy.remaining(library.usage(policy,LocalDate.now(WindowsCatalog.ZONE)));
            long cap=policy.maximum()==0?Long.MAX_VALUE:policy.maximum()*WindowsLimits.MB;
            if(allowance==0){status("quota_full");return;}
            if(t.bytes()>Math.min(cap,allowance)){skipped++;continue;}
            status("progress",position,rows.size());
            try{
                if(t.archive()){
                    var album=WindowsZip.download(t,target,layout,Math.min(cap,allowance),current.unpack,current.removeZip,
                            ()->cancel.get()||auto&&!automatic);
                    library.record(t,album.paths(),album.bytes());
                    if(current.grouped&&current.unpack)albums=library.extracted();
                    known.add(t.key());saved++;continue;
                }
                Path path=WindowsDownloads.save(t,target,layout,Math.min(cap,allowance),compare&&compareBytes?references:null,current.grouped?albums:Map.of(),()->cancel.get()||auto&&!automatic);
                library.record(t,path);known.add(t.key());saved++;
            }catch(WindowsLimits.Exceeded|WindowsDownloads.AlreadyPresent limit){skipped++;}
            catch(IOException failure){
                if(cancel.get()||auto&&!automatic){status("stopped");return;}
                if(auto&&target.locate(WindowsDestination.SYSTEM).isEmpty()){
                    reconnect.missed();status("waiting");return;
                }
                networkProblem=WindowsNetwork.problem(failure,networkProblem);
                library.failed(t);failed++;
            }
        }
        showUsage();
        if(networkProblem!=null)status(networkProblem);else status("done",saved,failed,skipped);
    }
    private void saveSchedule(){
        if(applyingBackup)return;
        WindowsSchedule plan=view.schedule();
        if(plan.equals(timetable))return;
        prefs.putInt("weekdays",plan.mask());prefs.putInt("startSlot",plan.start());
        prefs.putInt("endSlot",plan.end());prefs.putInt("interval",plan.minutes());
        timetable=plan;
        nextCheck=System.nanoTime();
        if(automatic)showWindow(plan.allows(LocalDateTime.now()));
    }
    private void showWindow(boolean active){
        inWindow=active;
        ui(()->{
            view.actions.get("update_now").setVisible(!automatic||!inWindow);
            if(automatic&&!inWindow&&!running.get())view.status.setText(tr("waiting_schedule"));
        });
    }
    static boolean catalogDue(long now,long checked,long retry){
        return (checked<=0||checked>now||now-checked>=TimeUnit.DAYS.toMillis(1))
                &&(retry<=now||retry-now>TimeUnit.HOURS.toMillis(1));
    }
    private void tick(){
        if(running.get())return;
        if(dailyCatalog&&catalogDue(System.currentTimeMillis(),lastCatalogCheck,retryCatalogAfter)
                &&!(automatic&&timetable.allows(LocalDateTime.now())&&!reconnect.pending()&&System.nanoTime()-nextCheck>=0)){
            refresh(true);return;
        }
        if(!automatic)return;
        boolean allowed=timetable.allows(LocalDateTime.now());
        if(allowed!=inWindow){
            showWindow(allowed);
            if(allowed&&timetable.minutes()<1440)nextCheck=System.nanoTime();
        }
        if(!allowed)return;
        if(reconnect.pending()){
            reconnect.poll(dest,WindowsDestination.SYSTEM).ifPresent(path->{
                prefs.put("path",path.toString());
                ui(()->folder(path.toString()));
                autoUpdate();
            });
        }else if(System.nanoTime()-nextCheck>=0)autoUpdate();
    }
    private void autoUpdate(){
        if(!automatic)return;
        boolean active=timetable.allows(LocalDateTime.now());
        showWindow(active);
        if(!active||running.get()){nextCheck=System.nanoTime();return;}
        nextCheck=System.nanoTime()+TimeUnit.MINUTES.toNanos(timetable.minutes());
        run(()->{
            if(!automatic||!timetable.allows(LocalDateTime.now()))return;
            if(dest==null||dest.locate(WindowsDestination.SYSTEM).isEmpty()){
                reconnect.missed();status("waiting");return;
            }
            download(recent(true),true);
        });
    }
    private static void ui(Runnable r){SwingUtilities.invokeLater(r);}
    private void status(String key,Object...args){ui(()->view.status.setText(tr(key,args)));}
    interface Work{void perform()throws Exception;}
    private void run(Work work){
        if(!running.compareAndSet(false,true)){status("wait");return;}
        cancel.set(false);ui(()->view.busy(true));
        worker.execute(()->{
            try{work.perform();}
            catch(Exception failure){status(cancel.get()?"stopped":WindowsNetwork.problem(failure,"error"));}
            finally{running.set(false);ui(()->view.busy(running.get()));}
        });
    }
    private static void captureDialog(String name,Runnable open){
        String dir=System.getenv("WINDOWS_SCREEN_REPORT");
        if(dir==null)return;
        AtomicReference<Throwable> failure=new AtomicReference<>();
        javax.swing.Timer timer=new javax.swing.Timer(800,e->{
            for(Window window:Window.getWindows())if(window instanceof JDialog d&&d.isShowing()){
                try{
                    Container pane=d.getContentPane();
                    var image=new java.awt.image.BufferedImage(pane.getWidth(),pane.getHeight(),java.awt.image.BufferedImage.TYPE_INT_RGB);
                    Graphics2D g=image.createGraphics();
                    try{pane.printAll(g);}finally{g.dispose();}
                    javax.imageio.ImageIO.write(image,"PNG",Path.of(dir,name+".png").toFile());
                }catch(Exception err){failure.set(err);}finally{d.dispose();}
                return;
            }
            failure.set(new IllegalStateException("Missing dialog"));
        });
        timer.setRepeats(false);timer.start();open.run();
        if(failure.get()!=null)throw new IllegalStateException(failure.get());
    }
    private static void smoke(Path fixture)throws Exception{
        Path tmp=Files.createTempDirectory("MusicUpdaterSmoke");
        if(System.getProperty("jpackage.app-path")!=null){
            var installed=new WindowsCatalog(tmp.resolve("included"));
            if(!installed.bundled(Path.of(System.getProperty("jpackage.app-path")).resolveSibling("catalog")))throw new IOException("No bundled catalog");
            if(!"Windows-ROOT".equals(System.getProperty("javax.net.ssl.trustStoreType")))throw new IOException("Missing Windows trust store");
            if(!Boolean.getBoolean("java.net.useSystemProxies"))throw new IOException("Missing system proxy support");
            var live=new WindowsCatalog(tmp.resolve("network"));
            if(!live.refresh(()->false)||live.snapshot()==null)throw new IOException("Live catalog failed");
        }
        String raw=Files.readString(fixture.resolve("catalog.json"));
        var m=CatalogDeliveryPackage.verify(raw,System.currentTimeMillis());
        CatalogDeliveryPackage.verifyAndUnpack(Files.copy(fixture.resolve("catalog.sqlite.gz"),tmp.resolve("test.gz")).toFile(),
                tmp.resolve(m.dbSha256+".db").toFile(),m,()->false);
        Files.writeString(tmp.resolve("catalog.json"),raw);
        var target=WindowsDestination.choose(tmp,WindowsDestination.SYSTEM);
        if(!target.locate(WindowsDestination.SYSTEM).orElseThrow().equals(tmp.toRealPath()))throw new IOException("Volume mismatch");
        var ref=new AtomicReference<WindowsApp>();
        SwingUtilities.invokeAndWait(()->{
            try{ref.set(new WindowsApp(tmp,false));}catch(Exception e){throw new IllegalStateException(e);}
        });
        WindowsApp a=ref.get();
        a.idle();
        SwingUtilities.invokeAndWait(()->{
            a.view.actions.get("sources").doClick();
        });
        a.idle();
        SwingUtilities.invokeAndWait(()->{
            if(a.view.sourceRows.getRowCount()!=50)throw new IllegalStateException("No recent source rows");
            String screenshots=System.getenv("WINDOWS_SCREEN_REPORT");
            if(screenshots!=null){
                var image=new java.awt.image.BufferedImage(a.view.getWidth(),a.view.getHeight(),java.awt.image.BufferedImage.TYPE_INT_RGB);
                Graphics2D g=image.createGraphics();
                try{a.view.printAll(g);javax.imageio.ImageIO.write(image,"PNG",Path.of(screenshots,"installed-sources.png").toFile());}
                catch(IOException e){throw new UncheckedIOException(e);}finally{g.dispose();}
            }
            a.view.actions.get("search").doClick();
            a.view.query.setText(WindowsView.tr("qa_query"));
            a.view.actions.get("find").doClick();
        });
        a.idle();
        SwingUtilities.invokeAndWait(()->{
            if(!a.frame.isShowing()||a.view.results.getRowCount()<100||!a.view.results.isShowing())
                throw new IllegalStateException("Missing catalog results");
            if(a.view.results.getVisibleRect().height/a.view.results.getRowHeight()<4)
                throw new IllegalStateException("Too little space for results");
            System.out.println("WINDOWS_VISIBLE_ROWS="+a.view.results.getRowCount());
            String dir=System.getenv("WINDOWS_SCREEN_REPORT");
            if(dir!=null){
                var image=new java.awt.image.BufferedImage(a.view.getWidth(),a.view.getHeight(),java.awt.image.BufferedImage.TYPE_INT_RGB);
                java.awt.Graphics2D graphics=image.createGraphics();
                try{
                    a.view.printAll(graphics);
                    javax.imageio.ImageIO.write(image,"PNG",Path.of(dir,"installed-search.png").toFile());
                }catch(IOException e){throw new UncheckedIOException(e);}
                finally{graphics.dispose();}
            }
            captureDialog("save-dialog",()->WindowsDialogs.inputName(a.frame,"save","name",tr("qa_query")));
            captureDialog("confirm-dialog",()->WindowsDialogs.confirm(a.frame,"choose",tr("choose_help")));
            captureDialog("folder-dialog",()->WindowsDialogs.folder(a.frame,"choose"));
            a.frame.dispose();
        });
        a.worker.shutdownNow();a.lockFile.close();
    }
    private void idle()throws Exception{
        worker.submit(()->{}).get(60,TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(()->{});
    }
    public static void main(String[] args){
        System.setProperty("awt.useSystemAAFontSettings","on");
        WindowsView.theme();
        UIManager.put("Button.foreground",WindowsView.INK);
        UIManager.put("Button.background",WindowsView.PANEL);
        UIManager.put("Button.gradient",null);
        if(args.length==2&&args[0].equals("--smoke-test")){
            try{smoke(Path.of(args[1]));System.exit(0);}
            catch(Throwable error){error.printStackTrace();System.exit(1);}
        }
        ui(()->{
            try{
                Path dir=Path.of(System.getenv().getOrDefault("LOCALAPPDATA",System.getProperty("user.home")),"MusicUpdater");
                new WindowsApp(dir,Arrays.asList(args).contains("--startup"));
            }catch(Exception failure){WindowsDialogs.confirm(null,"app",tr("first_error"));}
        });
    }
}
