package com.musicupdater.app;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.*;
import java.io.File;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Callable;
import static com.musicupdater.app.WindowsView.*;

final class WindowsDialogs {
    private final JDialog dialog;
    private final JPanel body=new JPanel(new BorderLayout(10,12));
    private final JPanel actions=new JPanel(new GridLayout(1,0,10,0));
    private boolean accepted;

    private WindowsDialogs(Window parent,String title){
        dialog=new JDialog(parent,tr(title),Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel card=card();
        card.setLayout(new BorderLayout(12,16));
        card.setBorder(new EmptyBorder(20,20,20,20));
        JLabel heading=label(tr(title),INK,20);
        heading.setHorizontalAlignment(SwingConstants.RIGHT);
        card.add(heading,BorderLayout.NORTH);
        body.setOpaque(false);actions.setOpaque(false);
        card.add(body);card.add(actions,BorderLayout.SOUTH);
        dialog.getRootPane().setBackground(BG);dialog.setContentPane(card);
        dialog.getRootPane().registerKeyboardAction(e->dialog.dispose(),KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),JComponent.WHEN_IN_FOCUSED_WINDOW);
    }
    private JButton action(String key,Runnable fn){
        JButton b=actionButton(key,false);
        b.addActionListener(e->fn.run());
        return b;
    }
    private JButton accept(String key){
        JButton b=action(key,()->{accepted=true;dialog.dispose();});
        b.setBackground(ACCENT);b.setForeground(BG);
        actions.add(b);
        dialog.getRootPane().setDefaultButton(b);
        return b;
    }
    private void show(boolean cancel){
        if(cancel)actions.add(action("cancel",dialog::dispose));
        dialog.applyComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
        dialog.pack();
        Rectangle usable=GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        dialog.setSize(Math.min(usable.width,Math.max(440,dialog.getWidth())),Math.min(usable.height,dialog.getHeight()));
        dialog.setLocationRelativeTo(dialog.getOwner());dialog.setVisible(true);
    }
    static String inputName(Window owner,String title,String caption,String initial){
        WindowsDialogs d=new WindowsDialogs(owner,title);
        JTextField field=new JTextField(initial);input(field);
        JLabel name=label(tr(caption),FAINT,16);name.setLabelFor(field);
        d.body.add(name,BorderLayout.NORTH);d.body.add(field);
        d.accept("ok");
        SwingUtilities.invokeLater(()->{field.requestFocusInWindow();field.selectAll();});
        d.show(true);
        return d.accepted?field.getText().strip():null;
    }
    static boolean confirm(Window owner,String title,String message){
        WindowsDialogs d=new WindowsDialogs(owner,title);
        JTextArea text=new JTextArea(message);
        text.setFont(BASE.deriveFont(16f));text.setEditable(false);text.setOpaque(false);
        text.setForeground(INK);text.setLineWrap(true);text.setWrapStyleWord(true);
        text.setSize(400,Short.MAX_VALUE);
        JScrollPane sc=scroll(text);sc.setOpaque(false);sc.getViewport().setOpaque(false);
        sc.setPreferredSize(new Dimension(420,Math.min(260,Math.max(44,text.getPreferredSize().height+8))));
        d.body.add(sc);d.accept("ok");d.show(owner!=null);
        return d.accepted;
    }
    static Path folder(Window owner,String title){
        WindowsDialogs d=new WindowsDialogs(owner,title);
        JList<File> files=new JList<>();
        files.setFixedCellHeight(42);files.setFont(BOLD);files.setBackground(BG);files.setForeground(INK);
        files.setSelectionBackground(ACTIVE);files.setSelectionForeground(ACCENT);
        files.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        files.setCellRenderer(new DefaultListCellRenderer(){
            @Override public Component getListCellRendererComponent(JList<?> l,Object value,int index,boolean selected,boolean focus){
                File f=(File)value;
                super.getListCellRendererComponent(l,f.getName().isEmpty()?f.toString():f.getName(),index,selected,false);
                putClientProperty("html.disable",Boolean.TRUE);setIcon(icon("entry_folder","b69fff",18));setIconTextGap(10);
                setHorizontalAlignment(SwingConstants.RIGHT);setBorder(new EmptyBorder(4,10,4,10));
                return this;
            }
        });
        JLabel location=label("",FAINT,15),error=label(" ",FAINT,14);
        location.putClientProperty("html.disable",Boolean.TRUE);
        JPanel header=new JPanel(new BorderLayout(8,4));header.setOpaque(false);
        JButton save=d.accept("use_folder");
        class Browser {
            File current;
            int revision;
            void load(Callable<File> target){
                int request=++revision;
                save.setEnabled(false);files.setEnabled(false);error.setText(tr("loading"));
                new SwingWorker<File[],Void>(){
                    File dir;
                    protected File[] doInBackground()throws Exception{
                        dir=target.call();
                        File[] entries=dir==null?File.listRoots():dir.listFiles(f->f.isDirectory()&&!f.isHidden());
                        if(entries==null)throw new java.io.IOException();
                        Arrays.sort(entries,Comparator.comparing(File::getName,String.CASE_INSENSITIVE_ORDER));
                        return entries;
                    }
                    protected void done(){
                        if(request!=revision||!d.dialog.isDisplayable())return;
                        try{
                            files.setListData(get());current=dir;
                            location.setText(dir==null?tr("drives"):dir.toString());error.setText(" ");
                            files.ensureIndexIsVisible(0);
                        }catch(Exception e){error.setText(tr("folder_error"));}
                        files.setEnabled(true);save.setEnabled(current!=null);
                    }
                }.execute();
            }
            void open(){File selected=files.getSelectedValue();if(files.isEnabled()&&selected!=null)load(()->selected);}
            void create(){
                if(current==null||!files.isEnabled())return;
                String name=inputName(d.dialog,"new_folder","folder_name","");
                if(name==null||name.isBlank())return;
                File parent=current;
                load(()->{
                    Path child=Path.of(name);
                    if(child.getRoot()!=null||child.getNameCount()!=1||name.equals(".")||name.equals(".."))throw new java.io.IOException();
                    return Files.createDirectory(parent.toPath().resolve(child)).toFile();
                });
            }
        }
        Browser browser=new Browser();
        header.add(d.action("up_folder",()->browser.load(()->browser.current==null?null:browser.current.getParentFile())),BorderLayout.EAST);
        header.add(location);header.add(d.action("drives",()->browser.load(()->null)),BorderLayout.WEST);
        files.addMouseListener(new MouseAdapter(){
            public void mouseClicked(MouseEvent e){
                int i=files.locationToIndex(e.getPoint());
                if(e.getClickCount()==2&&i>=0&&files.getCellBounds(i,i).contains(e.getPoint()))browser.open();
            }
        });
        files.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER,0),"openFolder");
        files.getActionMap().put("openFolder",new AbstractAction(){public void actionPerformed(ActionEvent e){browser.open();}});
        JPanel paths=new JPanel(new BorderLayout(0,7));paths.setOpaque(false);paths.add(header,BorderLayout.NORTH);
        JPanel shortcuts=new JPanel(new GridLayout(1,3,8,0));shortcuts.setOpaque(false);
        shortcuts.add(d.action("home_folder",()->browser.load(()->new File(System.getProperty("user.home")))));
        shortcuts.add(d.action("music_folder",()->browser.load(()->new File(System.getProperty("user.home"),"Music"))));
        shortcuts.add(d.action("downloads_folder",()->browser.load(()->new File(System.getProperty("user.home"),"Downloads"))));
        paths.add(shortcuts);d.body.add(paths,BorderLayout.NORTH);
        JScrollPane sc=scroll(files);sc.setPreferredSize(new Dimension(525,295));d.body.add(sc);
        d.body.add(error,BorderLayout.SOUTH);d.actions.add(d.action("new_folder",browser::create));
        browser.load(()->new File(System.getProperty("user.home")));
        d.show(true);
        return d.accepted?browser.current.toPath():null;
    }
}
