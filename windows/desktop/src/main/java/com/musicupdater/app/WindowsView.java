package com.musicupdater.app;

import javax.swing.*;
import javax.swing.border.*;
import javax.swing.table.*;
import java.awt.*;
import java.time.*;
import java.util.*;
import java.util.List;
import static com.musicupdater.app.WindowsCatalog.Track;

final class WindowsView extends JPanel {
    static final Color BG=new Color(0x0c1019), PANEL=new Color(0x192333), INK=new Color(0xf3f1ff),
            FAINT=new Color(0xbac5d9),ACCENT=new Color(0xb9a5ff),ACTIVE=new Color(0x393151);
    static final Font BASE=new Font("Dialog",Font.PLAIN,15);
    static final Properties labels=load();
    private static Properties load(){
        try(var in=WindowsView.class.getResourceAsStream("/strings.xml")){
            Properties p=new Properties();
            var f=javax.xml.parsers.DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            var entries=f.newDocumentBuilder().parse(in).getElementsByTagName("string");
            for(int i=0;i<entries.getLength();i++){
                var node=(org.w3c.dom.Element)entries.item(i);
                p.setProperty(node.getAttribute("name"),node.getTextContent());
            }
            return p;
        }catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    static String tr(String key,Object...args){return String.format(Locale.ROOT,Objects.requireNonNull(labels.getProperty(key),key),args);}
    final Map<String,JButton> actions=new LinkedHashMap<>(),navigation=new LinkedHashMap<>();
    final Map<String,JCheckBox> sources=new LinkedHashMap<>();
    final JCheckBox auto=check("auto"),startup=check("startup"),filter=check("filter");
    final JTextField query=new JTextField(19);
    final JSpinner from=date(),to=date(),days=new JSpinner(new SpinnerNumberModel(1,0,365,1));
    final JLabel status=label("",FAINT,14),folder=label(tr("none"),FAINT,15),counter=label("",ACCENT,15),
            heading=label(tr("recent"),INK,25),version=label(tr("no_catalog"),FAINT,14);
    final JList<String> library=new JList<>();
    final Table rows=new Table();
    final JTable results=new JTable(rows);
    final CardLayout screens=new CardLayout(),criteria=new CardLayout();
    final JPanel pages=new JPanel(screens),searchFields=new JPanel(criteria),filters=column();
    final JPanel quick=row(),saveBar=row();
    boolean dates;
    String screen="home";
    private static JSpinner date(){
        JSpinner s=new JSpinner(new SpinnerDateModel());
        s.setEditor(new JSpinner.DateEditor(s,"dd/MM/yyyy"));
        s.setPreferredSize(new Dimension(135,34));return s;
    }
    static LocalDate day(JSpinner s){return ((Date)s.getValue()).toInstant().atZone(ZoneId.systemDefault()).toLocalDate();}
    static JLabel label(String name,Color fg,int size){
        var l=new JLabel(name);l.setForeground(fg);l.setFont(BASE.deriveFont(size>=15?Font.BOLD:Font.PLAIN,(float)size));return l;
    }
    static JCheckBox check(String name){
        JCheckBox c=new JCheckBox(tr(name));c.setOpaque(false);c.setForeground(INK);c.setFont(BASE.deriveFont(Font.BOLD));return c;
    }
    @Override public void paint(Graphics graphics){
        Graphics2D g=(Graphics2D)graphics.create();
        try{
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            super.paint(g);
        }finally{g.dispose();}
    }
    static JPanel row(){
        JPanel p=new JPanel(new FlowLayout(FlowLayout.LEADING,8,6));p.setOpaque(false);return p;
    }
    static JPanel column(){
        JPanel p=new JPanel();p.setLayout(new BoxLayout(p,BoxLayout.Y_AXIS));p.setOpaque(false);return p;
    }
    static void line(JPanel p,Component...children){
        JPanel row=row();for(Component c:children)row.add(c);p.add(row);
    }
    static JPanel card(){
        JPanel p=column();p.setOpaque(true);p.setBackground(PANEL);p.setBorder(new EmptyBorder(12,14,12,14));return p;
    }
    JButton button(String key){
        JButton b=new JButton(tr(key)){
            @Override protected void paintComponent(Graphics g){
                g.setColor(getModel().isRollover()?getBackground().brighter():getBackground());
                g.fillRoundRect(0,0,getWidth(),getHeight(),17,17);
                if(isFocusOwner()){g.setColor(FAINT);g.drawRoundRect(1,1,getWidth()-3,getHeight()-3,17,17);}
                super.paintComponent(g);
            }
        };
        b.setContentAreaFilled(false);b.setRolloverEnabled(true);
        b.setFont(BASE.deriveFont(Font.BOLD));
        b.setForeground(INK);b.setBackground(PANEL);b.setFocusPainted(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(new EmptyBorder(9,14,9,14));
        actions.put(key,b);return b;
    }
    void highlight(String key,boolean enabled){
        JButton b=actions.get(key);
        b.setBackground(enabled?ACCENT:PANEL);b.setForeground(enabled?BG:INK);
    }
    WindowsView(){
        super(new BorderLayout(20,16));setBackground(BG);setBorder(new EmptyBorder(20,22,16,22));
        JPanel rail=column();rail.setPreferredSize(new Dimension(176,400));
        JLabel brand=label(tr("app"),ACCENT,21);brand.setAlignmentX(.5f);rail.add(brand);rail.add(Box.createVerticalStrut(28));
        for(String key:List.of("home","search","library","sources","settings")){
            JButton b=button(key);b.setMaximumSize(new Dimension(176,48));b.setAlignmentX(.5f);
            b.setHorizontalAlignment(SwingConstants.RIGHT);rail.add(b);rail.add(Box.createVerticalStrut(8));
            navigation.put(key,b);b.addActionListener(e->showScreen(key));
        }
        rail.add(Box.createVerticalGlue());add(rail,BorderLayout.EAST);
        JPanel content=new JPanel(new BorderLayout(0,12));content.setOpaque(false);
        JPanel head=new JPanel(new BorderLayout());head.setOpaque(false);head.add(heading,BorderLayout.EAST);head.add(version,BorderLayout.WEST);
        content.add(head,BorderLayout.NORTH);content.add(pages,BorderLayout.CENTER);pages.setOpaque(false);
        content.add(status,BorderLayout.SOUTH);add(content,BorderLayout.CENTER);
        JPanel listing=new JPanel(new BorderLayout(0,10));listing.setOpaque(false);
        JPanel top=column();quick.add(button("refresh"));top.add(quick);
        line(filters,button("by_name"),button("by_date"));
        query.setFont(BASE);query.setHorizontalAlignment(JTextField.RIGHT);
        query.setPreferredSize(new Dimension(270,34));query.setBackground(PANEL);query.setForeground(INK);query.setCaretColor(INK);
        query.setBorder(new CompoundBorder(BorderFactory.createLineBorder(FAINT),new EmptyBorder(4,8,4,8)));
        JPanel name=row();name.add(label(tr("query"),FAINT,14));name.add(query);
        JPanel range=row();range.add(label(tr("from"),FAINT,14));range.add(from);range.add(label(tr("to"),FAINT,14));range.add(to);
        searchFields.setOpaque(false);searchFields.add(name,"name");searchFields.add(range,"range");
        JPanel input=new JPanel(new BorderLayout());input.setOpaque(false);input.add(searchFields,BorderLayout.CENTER);input.add(button("find"),BorderLayout.WEST);
        filters.add(input);top.add(filters);listing.add(top,BorderLayout.NORTH);
        actions.get("by_name").addActionListener(e->mode(false));actions.get("by_date").addActionListener(e->mode(true));
        query.addActionListener(e->actions.get("find").doClick());mode(false);highlight("find",true);
        results.setRowHeight(42);results.setShowVerticalLines(false);results.setGridColor(new Color(0x303e52));
        results.setBackground(PANEL);results.setForeground(INK);results.setFont(BASE);results.setSelectionBackground(ACTIVE);results.setSelectionForeground(Color.WHITE);
        results.getTableHeader().setReorderingAllowed(false);results.getTableHeader().setFont(BASE.deriveFont(Font.BOLD));
        results.getTableHeader().setPreferredSize(new Dimension(0,37));results.getTableHeader().setBackground(ACTIVE);results.getTableHeader().setForeground(INK);
        int[] widths={275,198,102,130,97};
        for(int i=0;i<widths.length;i++)results.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        DefaultTableCellRenderer r=new DefaultTableCellRenderer();
        r.setHorizontalAlignment(SwingConstants.RIGHT);results.setDefaultRenderer(Object.class,r);
        JScrollPane table=scroll(results);
        table.setColumnHeaderView(results.getTableHeader());
        listing.add(table,BorderLayout.CENTER);
        JPanel tools=column();saveBar.add(button("save"));saveBar.add(button("saved"));
        line(tools,button("select"),button("all"),button("stop"),counter);highlight("select",true);tools.add(saveBar);
        listing.add(tools,BorderLayout.SOUTH);pages.add(listing,"results");
        JPanel prefs=card();line(prefs,label(tr("updates"),ACCENT,20));
        line(prefs,button("choose"),folder);line(prefs,auto);line(prefs,label(tr("auto_help"),FAINT,14));
        line(prefs,label(tr("days"),INK,15),days);line(prefs,filter);line(prefs,startup);
        line(prefs,label(tr("format"),FAINT,14));pages.add(topAligned(prefs),"settings");
        JPanel src=card();
        for(String key:List.of("nigun","news","shmil","bot")){
            JCheckBox box=check(key);box.setSelected(true);sources.put(key,box);line(src,box);
        }
        pages.add(topAligned(src),"sources");
        JPanel lib=new JPanel(new BorderLayout(0,10));lib.setOpaque(false);
        library.setBackground(PANEL);library.setForeground(INK);library.setFont(BASE);library.setFixedCellHeight(36);
        lib.add(scroll(library),BorderLayout.CENTER);lib.add(button("open_folder"),BorderLayout.SOUTH);pages.add(lib,"library");
        applyComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
        showScreen("home");
    }
    static Component topAligned(JPanel card){JPanel p=new JPanel(new BorderLayout());p.setOpaque(false);p.add(card,BorderLayout.NORTH);return scroll(p);}
    static JScrollPane scroll(Component c){JScrollPane sc=new JScrollPane(c);sc.setBorder(null);sc.getViewport().setBackground(BG);return sc;}
    void mode(boolean range){
        dates=range;criteria.show(searchFields,range?"range":"name");highlight("by_name",!range);highlight("by_date",range);
    }
    void showScreen(String key){
        screen=key;boolean home=key.equals("home"),search=key.equals("search");
        quick.setVisible(home);filters.setVisible(search);saveBar.setVisible(search);
        heading.setText(tr(home?"recent":key.equals("library")?"saved_here":key));
        navigation.forEach((name,b)->{b.setForeground(name.equals(key)?ACCENT:INK);b.setBackground(name.equals(key)?ACTIVE:PANEL);});
        screens.show(pages,home||search?"results":key);revalidate();repaint();
    }
    static final class Table extends AbstractTableModel{
        List<Track> tracks=List.of();
        final String[] fields={"title","artist","date","source","size"};
        public int getColumnCount(){return fields.length;}
        public int getRowCount(){return tracks.size();}
        public String getColumnName(int col){return tr(fields[col]);}
        public Object getValueAt(int n,int col){
            Track t=tracks.get(n);
            return switch(col){
                case 0->t.title();case 1->t.artist();case 2->t.date()>0?java.time.LocalDate.parse(t.day()).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")):"";case 3->tr(t.source());
                default->t.bytes()>0?String.format(Locale.ROOT,"%.1f MB",t.bytes()/1048576d):"—";
            };
        }
    }
}
