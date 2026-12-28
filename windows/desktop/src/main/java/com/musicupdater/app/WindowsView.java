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
    static final Color BG=new Color(0x0c1019), EDGE=new Color(0x495d77), PANEL=new Color(0x202938), INK=new Color(0xf3f1ff),
            FAINT=new Color(0xbac5d9),ACCENT=new Color(0xb69fff),ACTIVE=new Color(0x2b2740);
    private static Font bundled(int weight){
        try(var in=WindowsView.class.getResourceAsStream("/hebrew"+weight+".ttf")){
            Font font=Font.createFont(Font.TRUETYPE_FONT,Objects.requireNonNull(in));
            GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(font);
            return font.deriveFont(15f);
        }catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    static final Font BASE=bundled(400),BOLD=bundled(700);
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
    final JToggleButton[] weekdays=new JToggleButton[7];
    final JComboBox<String> months=new JComboBox<>(new String[]{tr("same_folder"),tr("gregorian_folder"),tr("hebrew_folder")});
    final JComboBox<String> startAt=new JComboBox<>(),endAt=new JComboBox<>(),period=new JComboBox<>();
    void schedule(WindowsSchedule schedule){
        for(int i=0;i<7;i++)weekdays[i].setSelected((schedule.mask()&(1<<i))!=0);
        startAt.setSelectedIndex(schedule.start());endAt.setSelectedIndex(schedule.end());
        period.setSelectedIndex(WindowsSchedule.PERIODS.indexOf(schedule.minutes()));
    }
    WindowsSchedule schedule(){
        int mask=0;
        for(int i=0;i<7;i++)if(weekdays[i].isSelected())mask|=1<<i;
        return new WindowsSchedule(mask,startAt.getSelectedIndex(),endAt.getSelectedIndex(),
                WindowsSchedule.PERIODS.get(period.getSelectedIndex()));
    }
    final JCheckBox archives=check("archives"),unpack=check("unpack"),removeZip=check("remove_zip");
    void archiveControls(){
        unpack.setEnabled(archives.isSelected());
        removeZip.setEnabled(archives.isSelected()&&unpack.isSelected());
    }
    final JCheckBox hebrewDates=check("hebrew_dates"),preferSmaller=check("smaller_files"),exactGroups=check("exact_groups");
    static final List<String> preferenceKeys=List.of("no_preference","nigun","news","shmil","bot");
    final List<JComboBox<String>> ranks=new ArrayList<>();
    boolean ranking;
    private String priority="no_preference";
    String priority(){return priority;}
    static boolean validPriority(String value){
        if("no_preference".equals(value))return true;
        List<String> ids=Arrays.asList(value.split(",",-1));
        return !ids.contains("no_preference")&&preferenceKeys.containsAll(ids)
                &&new HashSet<>(ids).size()==ids.size();
    }
    void priority(String value){
        priority=validPriority(value)?value:"no_preference";
        var order=priority.split(",");
        ranking=true;
        try{
            for(int i=0;i<ranks.size();i++)ranks.get(i).setSelectedIndex(i<order.length?preferenceKeys.indexOf(order[i]):0);
        }finally{ranking=false;}
    }
    void rank(int slot){
        if(ranking)return;
        int selected=ranks.get(slot).getSelectedIndex();
        List<String> order=new ArrayList<>();
        if(!priority.equals("no_preference"))order.addAll(Arrays.asList(priority.split(",")));
        if(selected==0){
            if(slot<order.size())order.remove(slot);
        }else{
            String source=preferenceKeys.get(selected);
            order.remove(source);
            order.add(Math.min(slot,order.size()),source);
        }
        priority(order.isEmpty()?"no_preference":String.join(",",order));
    }
    final JComboBox<String> density=new JComboBox<>(new String[]{tr("compact"),tr("normal"),tr("spacious")});
    private JPanel pickerRow(String key,JPanel picker){
        JPanel row=new JPanel(new BorderLayout(6,0));row.setOpaque(false);
        row.add(label(tr(key),FAINT,14),BorderLayout.LINE_START);row.add(picker);return row;
    }
    static final class HebrewPicker extends JPanel {
        final JComboBox<String> year=new JComboBox<>(),month=new JComboBox<>(),number=new JComboBox<>();
        final List<Integer> years=new ArrayList<>(),starts=new ArrayList<>();
        final JSpinner model;
        boolean syncing;
        HebrewPicker(JSpinner model){
            super(new BorderLayout(5,0));
            this.model=model;
            setOpaque(false);
            var all=WindowsMonths.years();
            for(int y:new LinkedHashSet<>(all.headMap(all.lastKey()).values())){
                years.add(y);
                year.addItem(HebrewYearFormatter.format(y));
            }
            for(var c:List.of(year,month,number)){
                styleChoice(c);
                c.setPreferredSize(new Dimension(c==number?65:90,34));
                c.addActionListener(e->{if(!syncing)select(c);});
            }
            add(number,BorderLayout.LINE_START);
            add(month,BorderLayout.CENTER);
            add(year,BorderLayout.LINE_END);
        }
        void select(JComboBox<String> changed){
            int index=Math.max(0,number.getSelectedIndex());
            if(changed==year){
                int prior=month.getSelectedIndex();
                populate(years.get(year.getSelectedIndex()));
                syncing=true;
                month.setSelectedIndex(Math.min(prior,starts.size()-1));
                syncing=false;
            }
            int start=starts.get(month.getSelectedIndex());
            int end=WindowsMonths.years().higherKey(start);
            LocalDate selected=LocalDate.ofEpochDay(Math.min(start+index,end-1));
            model.setValue(Date.from(selected.atStartOfDay(ZoneId.systemDefault()).toInstant()));
            sync();
        }
        void populate(int y){
            syncing=true;
            starts.clear();month.removeAllItems();
            var all=WindowsMonths.years();
            for(var entry:all.headMap(all.lastKey()).entrySet())if(entry.getValue()==y){
                starts.add(entry.getKey());
                String label=WindowsMonths.monthLabel(entry.getKey());
                month.addItem(label.substring(0,label.lastIndexOf(' ')));
            }
            syncing=false;
        }
        boolean sync(){
            int day=(int)WindowsView.day(model).toEpochDay();
            var all=WindowsMonths.years();
            if(day<all.firstKey()||day>=all.lastKey())return false;
            int start=all.floorKey(day),y=all.get(start);
            if(!starts.contains(start))populate(y);
            syncing=true;
            year.setSelectedIndex(years.indexOf(y));
            month.setSelectedIndex(starts.indexOf(start));
            int length=all.higherKey(start)-start;
            if(number.getItemCount()!=length){
                number.removeAllItems();
                for(int i=1;i<=length;i++)number.addItem(HebrewYearFormatter.format(i));
            }
            number.setSelectedIndex(day-start);
            syncing=false;
            return true;
        }
    }
    final JCheckBox fixedStart=check("fixed_start");
    final JSpinner updateFrom=date();
    final HebrewPicker updateHebrew=new HebrewPicker(updateFrom);
    private JPanel rollingRow;
    private final JPanel fixedRow=band(label(tr("from"),INK,16),updateFrom);
    private final JPanel fixedHebrewRow=band(pickerRow("from",updateHebrew));
    void updateRange(){
        boolean fixed=fixedStart.isSelected();
        boolean hebrew=fixed&&hebrewDates.isSelected()&&updateHebrew.sync();
        rollingRow.setVisible(!fixed);
        fixedRow.setVisible(fixed&&!hebrew);
        fixedHebrewRow.setVisible(hebrew);
        revalidate();
    }
    HebrewPicker fromHebrew,toHebrew;
    private JPanel hebrewLine,datesPanel;
    void calendarLabels(){
        boolean hebrew=hebrewDates.isSelected();
        rows.hebrew=hebrew;sourceRows.hebrew=hebrew;
        hebrew=hebrew&&fromHebrew.sync()&&toHebrew.sync();
        datesPanel.setVisible(!hebrew);
        hebrewLine.setVisible(hebrew);
        if(rollingRow!=null)updateRange();
        repaint();
    }
    final JCheckBox dailyCatalog=check("daily_catalog");
    final JLabel catalogDate=label(tr("no_catalog"),FAINT,15);
    final JCheckBox auto=check("auto"),startup=check("startup"),filter=check("filter");
    final JTextField query=new JTextField(19);
    final JSpinner from=date(),to=date(),days=new JSpinner(new SpinnerNumberModel(1,0,365,1));
    final JComboBox<String> order=new JComboBox<>(Arrays.stream(WindowsCatalog.Order.values())
            .map(v->tr("order_"+v.name())).toArray(String[]::new));
    final JPanel sortBar=new JPanel(new FlowLayout(FlowLayout.CENTER,8,4));
    final JLabel status=label("",FAINT,14),folder=label(tr("none"),FAINT,15),counter=label("",ACCENT,15),
            heading=label(tr("recent"),INK,25),version=label(tr("no_catalog"),FAINT,14);
    final JLabel subtitle=label("",FAINT,14),resultHeading=label("",INK,19),emptyState=label("",FAINT,16);
    final JTextField dailyMb=new JTextField(),monthlyMb=new JTextField(),resetDay=new JTextField(),
            maximumMb=new JTextField(),deferMb=new JTextField(),excluded=new JTextField();
    final JLabel usageLine=label(" ",ACCENT,16);
    void limits(WindowsLimits limits){
        dailyMb.setText(""+limits.daily());monthlyMb.setText(""+limits.monthly());resetDay.setText(""+limits.reset());
        maximumMb.setText(""+limits.maximum());deferMb.setText(""+limits.defer());excluded.setText(String.join(", ",limits.words()));
    }
    WindowsLimits limits(boolean quota,WindowsLimits current){
        if(quota)return new WindowsLimits(Integer.parseInt(dailyMb.getText().strip()),Integer.parseInt(monthlyMb.getText().strip()),
            Integer.parseInt(resetDay.getText().strip()),current.maximum(),current.defer(),current.words());
        return new WindowsLimits(current.daily(),current.monthly(),current.reset(),Integer.parseInt(maximumMb.getText().strip()),
            Integer.parseInt(deferMb.getText().strip()),Arrays.asList(excluded.getText().split(",")));
    }
    static JPanel quotaPresets(JTextField field,int... sizes){
        JButton[] buttons=new JButton[sizes.length];
        for(int i=0;i<sizes.length;i++){
            int size=sizes[i];
            var button=actionButton(size<1024?"quota_mb":"quota_gb",false,size<1024?size:size/1024);
            button.addActionListener(e->field.setText(Integer.toString(size)));
            buttons[i]=button;
        }
        Runnable mark=()->{
            for(int i=0;i<sizes.length;i++){
                boolean active=Integer.toString(sizes[i]).equals(field.getText().strip());
                buttons[i].setBackground(active?ACTIVE:BG);
                buttons[i].setForeground(active?ACCENT:INK);
            }
        };
        onText(field,mark);mark.run();
        return band(buttons);
    }
    private static void limitField(JPanel group,String key,JTextField field){
        input(field);field.setHorizontalAlignment(SwingConstants.CENTER);
        JLabel title=label(tr(key),INK,16);title.setLabelFor(field);title.setHorizontalAlignment(SwingConstants.RIGHT);
        group.add(band(title,field));
    }
    final JLabel referenceStatus=label("",ACCENT,15);
    final JCheckBox compareBytes=check("compare_bytes");
    void referenceBusy(boolean busy){
        actions.get("scan_reference").setVisible(!busy);actions.get("stop_reference").setVisible(busy);
        actions.get("clear_reference").setEnabled(!busy);revalidate();repaint();
    }
    final JLabel scanInfo=label("",FAINT,14);
    final JTextField libraryQuery=new JTextField(),journalQuery=new JTextField();
    final JPanel journalTools=card();
    private final JPanel preferencePages=new JPanel(null){
        private int arrange(boolean position){
            int cols=getWidth()>=1320?2:1;
            int width=(getWidth()-(cols-1)*12)/cols;
            int[] heights=new int[cols];
            for(Component c:getComponents()){
                int col=cols==2&&heights[1]<heights[0]?1:0;
                int full=c==sections.get("guide")?getWidth():width;
                if(full>width){col=0;heights[0]=Math.max(heights[0],heights[1]);}
                int h=c.getPreferredSize().height;
                if(position)c.setBounds(getWidth()-full-col*(width+12),heights[col],full,h);
                heights[col]+=h+12;
            }
            return Arrays.stream(heights).max().orElse(0);
        }
        @Override public Dimension getPreferredSize(){return new Dimension(Math.max(500,getWidth()),arrange(false));}
        @Override public void doLayout(){arrange(true);}
    };
    private final Map<String,JPanel> sections=new LinkedHashMap<>();
    private JScrollPane settingsScroll;
    void openSection(String key){
        sections.forEach((id,panel)->{
            JButton item=actions.get(id);
            item.setBackground(key.equals(id)?ACTIVE:PANEL);
            item.setForeground(key.equals(id)?ACCENT:INK);
        });
        JPanel target=sections.get(key);
        var viewport=settingsScroll.getViewport();
        int end=Math.max(0,viewport.getViewSize().height-viewport.getHeight());
        viewport.setViewPosition(new Point(0,Math.min(end,target.getY())));
    }
    private final JLabel brand=new JLabel();
    private ImageIcon fullLogo,compactLogo;
    @Override public void doLayout(){
        boolean compact=getHeight()<690;
        boolean home="home".equals(screen);
        brand.setIcon(compact?compactLogo:fullLogo);
        version.setVisible(!home||compact);
        if(homeCatalog.getParent()!=null)homeCatalog.getParent().getParent().setVisible(!compact);
        super.doLayout();
    }
    private final JLabel updateMode=label(tr("manual_mode"),FAINT,14);
    private final JLabel activity=label(tr("idle_state"),FAINT,14);
    private final JLabel homeCatalog=label(tr("no_catalog"),FAINT,14);
    private boolean showCompleted;
    private final JPanel contentRows=new JPanel(new CardLayout());
    final JList<WindowsLibrary.Entry> history=new JList<>();
    private List<WindowsLibrary.Entry> events=List.of();
    void completed(List<WindowsLibrary.Entry> data){events=List.copyOf(data);}
    private List<Track> failed=List.of();
    void failures(List<Track> data){
        failed=List.copyOf(data);filterFailures();
    }
    private void filterFailures(){
        if(!screen.equals("journal"))return;
        String text=journalQuery.getText().strip().toLowerCase(Locale.ROOT);
        var cards=(CardLayout)contentRows.getLayout();
        for(String key:List.of("completed","failed_tab")){
            boolean active=key.equals("completed")==showCompleted;
            actions.get(key).setBackground(active?ACTIVE:BG);
            actions.get(key).setForeground(active?ACCENT:FAINT);
        }
        actions.get("retry").setVisible(!showCompleted);
        actions.get("play_history").setVisible(showCompleted);
        resultHeading.setText(tr(showCompleted?"completed":"failures"));
        if(showCompleted){
            var filtered=events.stream().filter(t->t.name().toLowerCase(Locale.ROOT).contains(text)).toArray(WindowsLibrary.Entry[]::new);
            history.setListData(filtered);
            cards.show(contentRows,filtered.length>0?"history":"empty");
            emptyState.setText(tr(events.isEmpty()?"no_history":"empty"));
            counter.setText(tr("count",filtered.length));
            downloadBar.setVisible(filtered.length>0||actions.get("stop").isVisible());
            return;
        }
        rows.tracks=failed.stream().filter(t->t.name().toLowerCase(Locale.ROOT).contains(text)).toList();
        rows.fireTableDataChanged();
        emptyState.setText(tr(failed.isEmpty()?"no_failures":"empty"));
        counter.setText(tr("count",rows.getRowCount()));
    }
    private static void onText(JTextField field,Runnable change){
        field.getDocument().addDocumentListener(new javax.swing.event.DocumentListener(){
            public void changedUpdate(javax.swing.event.DocumentEvent e){change.run();}
            public void insertUpdate(javax.swing.event.DocumentEvent e){change.run();}
            public void removeUpdate(javax.swing.event.DocumentEvent e){change.run();}
        });
    }
    private List<String> files=List.of();
    private List<String> fileNames=List.of();
    final JLabel libraryCount=label("",new Color(0x68dfcd),21);
    final JList<String> library=new JList<>(),savedLists=new JList<>();
    final JPanel savedDetails=column();
    private final JScrollPane savedChoices=scroll(savedLists);
    final Table rows=new Table(),sourceRows=new Table();
    final Map<String,JLabel> sourceTotals=new LinkedHashMap<>();
    final Map<String,JButton> sourceActions=new LinkedHashMap<>();
    private final JLabel browseTitle=label("",INK,19);
    private String sourceKey="nigun";
    private Map<String,WindowsCatalog.Source> overview=Map.of();
    void showSources(Map<String,WindowsCatalog.Source> data){
        overview=data;
        sourceTotals.forEach((key,total)->{
            WindowsCatalog.Source src=data.get(key);
            total.setText(tr("source_count",src==null?0:src.count()));
        });
        browse(sourceKey);
    }
    private void browse(String key){
        sourceKey=key;
        sourceActions.forEach((id,b)->{
            b.setBackground(id.equals(key)?ACTIVE:BG);b.setForeground(id.equals(key)?ACCENT:INK);
        });
        browseTitle.setText(tr("source_latest",tr(key)));
        var src=overview.get(key);
        sourceRows.tracks=src==null?List.of():src.latest();
        sourceRows.fireTableDataChanged();
    }
    java.util.function.BiConsumer<Track,String> trackAction=(track,action)->{};
    final JTable results=songTable(rows);
    private JTable songTable(Table rows){
        return new JTable(rows){
        private String pressed="";
        private Track target;
        private String actionAt(Point p){
            int n=rowAtPoint(p);
            return n<0?"":WindowsSongCard.hit(p.x,p.y-getCellRect(n,0,true).y,getRowHeight());
        }
        @Override public String getToolTipText(java.awt.event.MouseEvent event){
            String key=actionAt(event.getPoint());
            return key.isEmpty()?null:tr(key);
        }
        @Override protected void processMouseEvent(java.awt.event.MouseEvent event){
            Point p=event.getPoint();
            if(SwingUtilities.isLeftMouseButton(event)){
                String key=actionAt(p);
                if(event.getID()==java.awt.event.MouseEvent.MOUSE_PRESSED){
                    pressed=key;target=key.isEmpty()?null:rows.tracks.get(rowAtPoint(p));
                    if(target!=null)return;
                }else if(event.getID()==java.awt.event.MouseEvent.MOUSE_RELEASED&&target!=null){
                    Track selected=target;target=null;
                    if(pressed.equals(key)&&selected==rows.tracks.get(rowAtPoint(p)))trackAction.accept(selected,key);
                    return;
                }else if(event.getID()==java.awt.event.MouseEvent.MOUSE_CLICKED&&!key.isEmpty())return;
            }
            super.processMouseEvent(event);
        }
        @Override public void changeSelection(int row,int col,boolean toggle,boolean extend){
            super.changeSelection(row,col,toggle||EventQueue.getCurrentEvent() instanceof java.awt.event.MouseEvent,extend);
        }
    };
    }
    final CardLayout screens=new CardLayout(),criteria=new CardLayout();
    final JPanel pages=new JPanel(screens),searchFields=new JPanel(criteria),filters=card();
    final JPanel quick=card(new Color(0x302744),new Color(0x211e35)),saveBar=card(),downloadBar=card();
    boolean dates;
    String screen="home";
    private static JSpinner date(){
        JSpinner s=new JSpinner(new SpinnerDateModel());
        s.setEditor(new JSpinner.DateEditor(s,"dd/MM/yyyy"));
        s.setPreferredSize(new Dimension(135,34));return s;
    }
    static LocalDate day(JSpinner s){return ((Date)s.getValue()).toInstant().atZone(ZoneId.systemDefault()).toLocalDate();}
    static JLabel label(String name,Color fg,int size){
        var l=new JLabel(name);l.setForeground(fg);l.setFont((size>=15?BOLD:BASE).deriveFont((float)size));return l;
    }
    static JCheckBox check(String name){
        JCheckBox c=new JCheckBox(tr(name));
        c.setIcon(new Icon(){
            public int getIconWidth(){return 44;}
            public int getIconHeight(){return 26;}
            public void paintIcon(Component component,Graphics g,int x,int y){
                g.setColor(c.isSelected()?ACCENT:EDGE);g.fillRoundRect(x,y+1,44,24,24,24);
                g.setColor(c.isSelected()?BG:FAINT);g.fillOval(x+(c.isSelected()?4:22),y+4,18,18);
            }
        });
        c.setIconTextGap(14);c.setHorizontalTextPosition(SwingConstants.RIGHT);
        c.setHorizontalAlignment(SwingConstants.RIGHT);
        c.setOpaque(false);c.setForeground(INK);c.setFont(BOLD);return c;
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
        if(children.length==1&&children[0] instanceof JCheckBox box){
            JPanel r=new JPanel(new BorderLayout());r.setOpaque(false);
            r.setBorder(new EmptyBorder(8,10,8,10));r.add(box);box.setHorizontalAlignment(SwingConstants.LEFT);
            box.setHorizontalTextPosition(SwingConstants.RIGHT);
            String text=box.getText();box.getAccessibleContext().setAccessibleName(text);box.setText("");
            JLabel name=label(text,INK,16);name.setLabelFor(box);
            name.addMouseListener(new java.awt.event.MouseAdapter(){
                public void mouseClicked(java.awt.event.MouseEvent e){box.doClick();}
            });
            r.add(name,BorderLayout.EAST);p.add(r);return;
        }
        JPanel row=row();for(Component c:children)row.add(c);p.add(row);
    }
    static JPanel card(){return card(new Color(0x2b344a),new Color(0x1c303b));}
    static JPanel card(Color start,Color end){
        return card(start,end,false);
    }
    static JPanel listCard(){
        JPanel p=card(new Color(0x2b344a),new Color(0x1c303b),true);
        p.setLayout(new GridLayout(0,1));
        return p;
    }
    static JPanel card(Color start,Color end,boolean renderer){
        JPanel p=new JPanel(){
            @Override protected void paintComponent(Graphics g){
                if(renderer)doLayout();
                Graphics2D pen=(Graphics2D)g.create();
                pen.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                pen.setPaint(new GradientPaint(0,0,start,getWidth()/2f,getHeight(),end));
                pen.fillRoundRect(0,0,getWidth()-1,getHeight()-1,32,32);
                pen.setColor(EDGE);pen.drawRoundRect(0,0,getWidth()-1,getHeight()-1,32,32);pen.dispose();
            }
        };
        p.setLayout(new BoxLayout(p,BoxLayout.Y_AXIS));p.setOpaque(false);p.setBorder(new EmptyBorder(8,12,8,12));return p;
    }
    static ImageIcon icon(String name,String color,int size){
        var img=new ImageIcon(Objects.requireNonNull(WindowsView.class.getResource("/"+name+"-"+color+".png")));
        return new ImageIcon(img.getImage().getScaledInstance(size,size,Image.SCALE_SMOOTH));
    }
    JButton button(String key){
        JButton b=actionButton(key,isNavigation(key));
        actions.put(key,b);return b;
    }
    private boolean isNavigation(String key){
        return java.util.Arrays.asList("home","search","library","sources","journal","settings").contains(key);
    }
    static JButton actionButton(String key,boolean nav,Object... values){
        JButton b=new JButton(tr(key.startsWith("back_")?"back_settings":key,values)){
            @Override protected void paintComponent(Graphics g){
                ((Graphics2D)g).setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(getModel().isRollover()?getBackground().brighter():getBackground());

                if(nav){
                    if(getBackground().equals(ACTIVE)||getModel().isRollover()||isFocusOwner())
                        g.fillRoundRect(6,0,getWidth()-12,getHeight(),22,22);
                }else if(getClientProperty("menuAccent") instanceof Color tone){
                    Graphics2D pen=(Graphics2D)g.create();
                    pen.fillRoundRect(0,0,getWidth(),getHeight(),17,17);
                    pen.setPaint(new GradientPaint(getWidth(),0,new Color(tone.getRed(),tone.getGreen(),tone.getBlue(),48),
                            0,getHeight(),new Color(tone.getRed(),tone.getGreen(),tone.getBlue(),3)));
                    pen.fillRoundRect(0,0,getWidth(),getHeight(),17,17);
                    pen.dispose();
                }else g.fillRoundRect(0,0,getWidth(),getHeight(),17,17);
                if(!nav&&!getBackground().equals(ACCENT)){g.setColor(isFocusOwner()||getBackground().equals(ACTIVE)?ACCENT:EDGE);g.drawRoundRect(1,1,getWidth()-3,getHeight()-3,17,17);}
                super.paintComponent(g);
            }
        };
        b.setContentAreaFilled(false);b.setRolloverEnabled(true);
        b.setFont(BOLD);
        b.setForeground(INK);b.setBackground(BG);b.setFocusPainted(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(new EmptyBorder(8,6,8,6));
        String drawable=switch(key){
            case "update_now"->"entry_download";case "refresh"->"action_refresh";case "find"->"nav_search";case "choose","scan_folder"->"entry_folder";
            case "save","saved"->"action_bookmark";case "select","all"->"entry_download";default->"";
        };
        if(!drawable.isEmpty())b.setIcon(icon(drawable,List.of("update_now","find","select").contains(key)?"101624":"b69fff",18));
        return b;
    }
    void highlight(String key,boolean enabled){
        JButton b=actions.get(key);
        b.setBackground(enabled?ACCENT:BG);b.setForeground(enabled?BG:INK);
    }
    private static JButton chevron(boolean up){
        JButton arrow=new JButton(){
            protected void paintComponent(Graphics graphics){
                Graphics2D g=(Graphics2D)graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                int x=getWidth()/2,y=getHeight()/2,d=up?-2:2;
                g.setColor(isEnabled()?ACCENT:EDGE);g.setStroke(new BasicStroke(1.7f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
                g.drawPolyline(new int[]{x-4,x,x+4},new int[]{y-d,y+d,y-d},3);g.dispose();
            }
        };
        arrow.setPreferredSize(new Dimension(23,16));arrow.setBorder(null);arrow.setOpaque(false);arrow.setFocusable(false);
        return arrow;
    }
    private static void styleChoice(JComboBox<?> choice){
        choice.setUI(new javax.swing.plaf.basic.BasicComboBoxUI(){
            protected JButton createArrowButton(){return chevron(false);}
            public void paintCurrentValueBackground(Graphics g,Rectangle r,boolean focus){}
        });
        choice.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(EDGE,1,true),new EmptyBorder(3,4,3,4)));
        choice.setFont(BOLD);choice.setBackground(BG);choice.setForeground(INK);
    }
    static void theme(){
        for(String key:List.of("OptionPane.background","Panel.background","ComboBox.background","TextField.background","List.background","ScrollBar.background","Spinner.background"))
            UIManager.put(key,PANEL);
        for(String key:List.of("OptionPane.messageForeground","ComboBox.foreground","TextField.foreground","List.foreground","TextField.caretForeground","Label.foreground"))
            UIManager.put(key,INK);
        UIManager.put("ComboBox.selectionBackground",ACTIVE);UIManager.put("ComboBox.selectionForeground",ACCENT);
        UIManager.put("OptionPane.yesButtonText",tr("ok"));UIManager.put("OptionPane.noButtonText",tr("cancel"));
        UIManager.put("OptionPane.okButtonText",tr("ok"));UIManager.put("OptionPane.cancelButtonText",tr("cancel"));
        UIManager.put("OptionPane.messageFont",BASE);UIManager.put("OptionPane.buttonFont",BOLD);
    }
    private static JLabel section(String key,String glyph){
        JLabel title=label(tr(key),INK,19);
        title.setHorizontalAlignment(SwingConstants.RIGHT);
        title.setIcon(icon(glyph,"b69fff",22));
        title.setHorizontalTextPosition(SwingConstants.LEFT);
        title.setIconTextGap(10);
        return title;
    }
    static void input(JTextField field){
        field.setSelectionColor(ACTIVE);field.setSelectedTextColor(ACCENT);
        field.setFont(BOLD.deriveFont(16f));field.setHorizontalAlignment(JTextField.RIGHT);
        field.setPreferredSize(new Dimension(270,46));field.setBackground(BG);field.setForeground(INK);field.setCaretColor(INK);
        field.setBorder(new EmptyBorder(7,14,7,14){
            public void paintBorder(Component c,Graphics g,int x,int y,int w,int h){
                g.setColor(c.hasFocus()?ACCENT:EDGE);g.drawRoundRect(x,y,w-1,h-1,20,20);
            }
        });
    }
    void scanning(boolean busy,boolean attached){
        actions.get("scan_folder").setVisible(!busy);
        actions.get("stop_scan").setVisible(busy);
        actions.get("detach_folder").setVisible(!busy&&attached);
        scanInfo.getParent().revalidate();
    }
    final JCheckBox copiesOnly=check("copies_only");
    Map<String,WindowsCopies.Pair> duplicates=Map.of();
    void markCopies(Map<String,WindowsCopies.Pair> found){
        duplicates=found;
        copiesOnly.setVisible(!found.isEmpty());
        copiesOnly.setText(tr("copies_count",found.size()));
        if(copiesOnly.isSelected()){
            if(found.isEmpty())copiesOnly.setSelected(false);
            filterLibrary();
        }
        copiesOnly.getParent().revalidate();
        updateRecycle();
        library.repaint();
    }
    private void updateRecycle(){
        String path=library.getSelectedValue();
        var action=actions.get("recycle_copy");
        action.setVisible(path!=null&&duplicates.containsKey(path));
        action.getParent().revalidate();
        action.getParent().repaint();
    }
    void libraryFiles(String[] paths){
        files=List.copyOf(Arrays.asList(paths));
        fileNames=files.stream().map(path->java.nio.file.Path.of(path).getFileName()
                .toString().toLowerCase(Locale.ROOT)).toList();
        filterLibrary();
    }
    private void filterLibrary(){
        String q=libraryQuery.getText().strip().toLowerCase(Locale.ROOT);
        String[] visible=java.util.stream.IntStream.range(0,files.size())
                .filter(i->q.isEmpty()||fileNames.get(i).contains(q)).mapToObj(files::get)
                .filter(path->!copiesOnly.isSelected()||duplicates.containsKey(path)).toArray(String[]::new);
        library.setListData(visible);
        libraryCount.setText(tr("library_count",visible.length,files.size()));
    }
    private void preference(JPanel menu,String key,String icon,JPanel pane){
        JButton entry=button(key);
        Color tone=switch(key){
            case "storage","filtering","reference_section","guide"->new Color(0x79d8bd);
            case "archive_options","catalog_options"->new Color(0x89caff);
            default->ACCENT;
        };
        entry.putClientProperty("menuAccent",tone);
        var image=new java.awt.image.BufferedImage(24,24,java.awt.image.BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics=image.createGraphics();
        try{
            icon(icon,"b69fff",24).paintIcon(entry,graphics,0,0);
            graphics.setComposite(AlphaComposite.SrcIn);
            graphics.setColor(tone);
            graphics.fillRect(0,0,24,24);
        }finally{graphics.dispose();}
        entry.setIcon(new ImageIcon(image));entry.setHorizontalAlignment(SwingConstants.RIGHT);
        entry.setIconTextGap(14);entry.setFont(BOLD.deriveFont(18f));entry.setBackground(PANEL);
        entry.setBorder(new EmptyBorder(8,12,8,12));entry.setPreferredSize(new Dimension(252,48));
        entry.setHorizontalTextPosition(SwingConstants.LEFT);
        entry.addActionListener(e->openSection(key));
        menu.add(entry);
        sections.put(key,pane);
        preferencePages.add(pane);
    }
    private static JPanel guide(){
        JPanel guide=column();
        String[] icons={"nav_home","entry_folder","nav_search","nav_library","entry_time","nav_journal"};
        for(int n=0;n<icons.length;n++){
            JPanel item=card();
            item.add(band(section("guide_title_"+n,icons[n])));
            JTextArea text=new JTextArea(tr("guide_body_"+n),2,1);
            text.setLineWrap(true);text.setWrapStyleWord(true);text.setEditable(false);
            text.setOpaque(false);text.setFont(BASE.deriveFont(16f));text.setForeground(FAINT);
            text.setComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
            item.add(band(text));guide.add(item);
            guide.add(Box.createVerticalStrut(10));
        }
        return guide;
    }
    WindowsView(){
        super(new BorderLayout(0,4));setBackground(BG);
        JPanel rail=new JPanel(new GridLayout(1,6,6,0));
        rail.setBackground(new Color(0x111927));rail.setBorder(new EmptyBorder(7,18,7,18));
        for(String key:List.of("home","search","library","journal","sources","settings")){
            JButton b=button(key);b.setHorizontalTextPosition(SwingConstants.CENTER);
            b.setVerticalTextPosition(SwingConstants.BOTTOM);b.setBorder(new EmptyBorder(4,12,3,12));
            b.setFont(BOLD.deriveFont(14f));
            rail.add(b);navigation.put(key,b);b.addActionListener(e->showScreen(key));
        }
        add(rail,BorderLayout.SOUTH);
        JPanel content=new JPanel(new BorderLayout(0,12));content.setOpaque(false);content.setBorder(new EmptyBorder(12,20,0,20));
        JPanel head=new JPanel(new BorderLayout());head.setOpaque(false);JPanel titles=new JPanel(new GridLayout(0,1));titles.setOpaque(false);
        heading.setHorizontalAlignment(SwingConstants.RIGHT);subtitle.setHorizontalAlignment(SwingConstants.RIGHT);
        titles.add(heading);titles.add(subtitle);head.add(titles,BorderLayout.EAST);head.add(version,BorderLayout.WEST);
        content.add(head,BorderLayout.NORTH);content.add(pages,BorderLayout.CENTER);pages.setOpaque(false);
        content.add(status,BorderLayout.SOUTH);add(content,BorderLayout.CENTER);
        JPanel listing=new JPanel(new BorderLayout(14,0){
            @Override public void layoutContainer(Container c){
                var controls=getLayoutComponent(BorderLayout.EAST);
                int width=Math.max(374,Math.min(660,Math.min(c.getWidth()-562,c.getWidth()*46/100)));
                if(controls!=null&&controls.getPreferredSize().width!=width)controls.setPreferredSize(new Dimension(width,400));
                super.layoutContainer(c);
            }
        });listing.setOpaque(false);
        JPanel top=column();
        var logo=new ImageIcon(Objects.requireNonNull(getClass().getResource("/banner.png")));
        fullLogo=new ImageIcon(logo.getImage().getScaledInstance(240,80,Image.SCALE_SMOOTH));
        compactLogo=new ImageIcon(logo.getImage().getScaledInstance(144,48,Image.SCALE_SMOOTH));
        brand.setIcon(fullLogo);
        brand.setHorizontalAlignment(SwingConstants.CENTER);head.add(brand,BorderLayout.CENTER);
        JPanel indicator=new JPanel(new BorderLayout(8,0));indicator.setOpaque(false);
        JLabel dot=new JLabel(new Icon(){
            public int getIconWidth(){return 10;}
            public int getIconHeight(){return 10;}
            public void paintIcon(Component c,Graphics graphics,int x,int y){
                Graphics2D g=(Graphics2D)graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(new Color(0x69deca));g.fillOval(x,y,8,8);g.dispose();
            }
        });
        indicator.add(dot,BorderLayout.EAST);
        updateMode.setHorizontalAlignment(SwingConstants.RIGHT);
        indicator.add(updateMode);indicator.add(activity,BorderLayout.WEST);
        quick.add(band(indicator));
        JLabel recent=label(tr("check_music"),INK,22);recent.setHorizontalAlignment(SwingConstants.CENTER);
        quick.add(band(recent));quick.add(band(hint("home_help")));quick.add(band(button("refresh")));
        quick.add(band(button("update_now")));highlight("update_now",true);
        JButton toggle=button("auto_toggle");
        toggle.setIcon(icon("entry_time","b69fff",18));toggle.setHorizontalTextPosition(SwingConstants.LEFT);
        quick.add(band(toggle));
        homeCatalog.setHorizontalAlignment(SwingConstants.RIGHT);
        homeCatalog.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1,0,0,0,EDGE),new EmptyBorder(9,3,1,3)));
        quick.add(band(homeCatalog));
        top.add(quick);
        journalTools.add(band(section("journal_search","nav_journal")));
        journalTools.add(band(button("failed_tab"),button("completed")));
        actions.get("failed_tab").addActionListener(e->{showCompleted=false;filterFailures();});
        actions.get("completed").addActionListener(e->{showCompleted=true;filterFailures();});
        input(journalQuery);journalTools.add(band(journalQuery));
        onText(journalQuery,this::filterFailures);top.add(journalTools);
        filters.add(band(section("criteria","nav_search")));filters.add(band(button("by_name"),button("by_date")));
        input(query);
        JPanel name=column();name.add(band(label(tr("query"),FAINT,14)));name.add(band(query));
        JPanel range=column();datesPanel=column();datesPanel.add(band(label(tr("from"),FAINT,14),label(tr("to"),FAINT,14)));
        datesPanel.add(band(from,to));range.add(datesPanel);
        fromHebrew=new HebrewPicker(from);toHebrew=new HebrewPicker(to);
        hebrewLine=column();hebrewLine.add(band(pickerRow("from",fromHebrew)));hebrewLine.add(band(pickerRow("to",toHebrew)));range.add(hebrewLine);
        from.addChangeListener(e->calendarLabels());to.addChangeListener(e->calendarLabels());
        hebrewDates.addItemListener(e->calendarLabels());calendarLabels();
        searchFields.setOpaque(false);searchFields.add(name,"name");searchFields.add(range,"range");
        for(JSpinner spinner:List.of(from,to,days,updateFrom)){
            spinner.setUI(new javax.swing.plaf.basic.BasicSpinnerUI(){
                protected Component createNextButton(){JButton b=chevron(true);installNextButtonListeners(b);return b;}
                protected Component createPreviousButton(){JButton b=chevron(false);installPreviousButtonListeners(b);return b;}
            });
            JTextField field=((JSpinner.DefaultEditor)spinner.getEditor()).getTextField();
            field.setHorizontalAlignment(JTextField.CENTER);field.setBackground(BG);field.setForeground(INK);
            field.setCaretColor(ACCENT);field.setFont(BOLD);
            spinner.setBorder(BorderFactory.createLineBorder(EDGE));
            spinner.setBackground(BG);
        }
        filters.add(searchFields);filters.add(band(button("find")));top.add(filters);
        actions.get("by_name").addActionListener(e->mode(false));actions.get("by_date").addActionListener(e->mode(true));
        query.addActionListener(e->actions.get("find").doClick());mode(false);highlight("find",true);
        ToolTipManager.sharedInstance().registerComponent(results);
        for(String key:List.of("play","download_track")){
            results.getInputMap().put(KeyStroke.getKeyStroke(key.equals("play")?"ENTER":"control D"),key);
            results.getActionMap().put(key,new AbstractAction(){
                public void actionPerformed(java.awt.event.ActionEvent e){
                    int n=results.getSelectedRow();if(n>=0)trackAction.accept(rows.tracks.get(n),key);
                }
            });
        }
        results.setRowHeight(96);results.setShowGrid(false);results.setIntercellSpacing(new Dimension(0,0));
        results.setBackground(BG);results.setTableHeader(null);
        results.setDefaultRenderer(Object.class,new WindowsSongCard());
        while(results.getColumnCount()>1)results.removeColumn(results.getColumnModel().getColumn(1));
        JScrollPane table=scroll(results);
        table.setOpaque(false);table.getViewport().setOpaque(false);
        results.setOpaque(false);
        JPanel resultPanel=card();
        resultPanel.setLayout(new BorderLayout(0,6));
        resultHeading.setHorizontalAlignment(SwingConstants.RIGHT);
        resultHeading.setHorizontalTextPosition(SwingConstants.LEFT);
        resultHeading.setIconTextGap(9);
        resultPanel.add(band(resultHeading),BorderLayout.NORTH);
        contentRows.setOpaque(false);
        history.setFixedCellHeight(92);history.setFixedCellWidth(400);history.setBackground(PANEL);
        history.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JPanel historyCard=listCard();
        JLabel historyName=label("",INK,16),historyMeta=label("",FAINT,14),historyPath=label("",FAINT,14);
        for(JLabel field:List.of(historyName,historyMeta,historyPath)){
            field.putClientProperty("html.disable",Boolean.TRUE);
            field.setHorizontalAlignment(SwingConstants.RIGHT);historyCard.add(field);
        }
        var when=java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault());
        history.setCellRenderer((list,item,n,selected,focus)->{
            historyName.setForeground(selected?ACCENT:INK);historyName.setText(item.name());
            historyMeta.setText(tr("history_meta",tr(item.source()),when.format(java.time.Instant.ofEpochMilli(item.at()))));
            historyPath.setText(item.path());return historyCard;
        });
        JScrollPane historyScroll=scroll(history);
        historyScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        historyScroll.getViewport().addChangeListener(e->{
            int w=historyScroll.getViewport().getExtentSize().width;
            if(w>0&&w!=history.getFixedCellWidth())history.setFixedCellWidth(w);
        });
        contentRows.add(historyScroll,"history");
        emptyState.setHorizontalAlignment(SwingConstants.CENTER);
        emptyState.setVerticalTextPosition(SwingConstants.BOTTOM);
        emptyState.setHorizontalTextPosition(SwingConstants.CENTER);emptyState.setIconTextGap(14);
        contentRows.add(table,"tracks");contentRows.add(emptyState,"empty");
        Runnable refreshRows=()->{
            boolean hasRows=rows.getRowCount()>0;
            ((CardLayout)contentRows.getLayout()).show(contentRows,hasRows?"tracks":"empty");
            downloadBar.setVisible(hasRows||actions.get("stop")!=null&&actions.get("stop").isVisible());
        };
        rows.addTableModelListener(e->refreshRows.run());refreshRows.run();
        resultPanel.add(contentRows);
        listing.add(resultPanel,BorderLayout.CENTER);
        counter.setHorizontalAlignment(SwingConstants.CENTER);
        styleChoice(order);
        order.setComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
        order.getAccessibleContext().setAccessibleName(tr("sort"));
        order.setPreferredSize(new Dimension(155,34));
        order.setRenderer(new DefaultListCellRenderer(){
            @Override public Component getListCellRendererComponent(JList<?> list,Object value,int index,boolean selected,boolean focus){
                super.getListCellRendererComponent(list,value,index,selected,focus);
                setBackground(selected?ACTIVE:BG);setForeground(selected?ACCENT:INK);
                setHorizontalAlignment(SwingConstants.CENTER);setBorder(new EmptyBorder(5,4,5,4));
                return this;
            }
        });
        sortBar.setOpaque(false);sortBar.setComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
        sortBar.add(label(tr("sort"),INK,15));sortBar.add(order);
        downloadBar.add(sortBar);
        downloadBar.add(band(counter,button("stop")));
        downloadBar.add(band(button("select"),button("all"),button("retry"),button("play_history")));
        history.addListSelectionListener(e->actions.get("play_history").setEnabled(history.getSelectedIndex()>=0));
        actions.get("play_history").setEnabled(false);
        highlight("select",true);
        saveBar.add(band(button("save")));
        saveBar.add(band(button("saved")));
        savedLists.setBackground(BG);savedLists.setForeground(INK);savedLists.setFont(BASE);
        savedLists.setSelectionBackground(ACTIVE);savedLists.setSelectionForeground(ACCENT);
        savedLists.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        savedLists.setFixedCellHeight(42);savedLists.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        savedLists.setCellRenderer((list,value,index,selected,focus)->{
            JLabel item=new JLabel(){
                @Override protected void paintComponent(Graphics g){
                    Graphics2D pen=(Graphics2D)g.create();
                    pen.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                    pen.setColor(selected?ACTIVE:PANEL);
                    pen.fillRoundRect(5,2,getWidth()-10,getHeight()-4,16,16);
                    pen.setColor(selected||focus?ACCENT:EDGE);
                    pen.drawRoundRect(5,2,getWidth()-11,getHeight()-5,16,16);
                    int y=getHeight()/2;
                    pen.setColor(ACCENT);
                    pen.setStroke(new BasicStroke(1.6f));
                    pen.drawPolyline(new int[]{21,16,21},new int[]{y-5,y,y+5},3);
                    pen.dispose();
                    super.paintComponent(g);
                }
            };
            item.putClientProperty("html.disable",Boolean.TRUE);item.setText(value);item.setToolTipText(" "+value);
            item.setFont(BOLD);item.setForeground(selected?ACCENT:INK);
            item.setBorder(new EmptyBorder(4,28,4,28));
            item.setHorizontalAlignment(SwingConstants.CENTER);return item;
        });
        savedChoices.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        savedChoices.setOpaque(false);
        savedLists.setOpaque(false);
        savedChoices.getViewport().setOpaque(false);
        savedChoices.getViewport().addChangeListener(e->{
            int width=savedChoices.getViewport().getExtentSize().width;
            if(width>0&&savedLists.getFixedCellWidth()!=width)savedLists.setFixedCellWidth(width);
        });
        savedDetails.add(savedChoices);savedDetails.add(band(button("open"),button("rename")));savedDetails.add(band(button("remove")));
        savedDetails.setVisible(false);saveBar.add(savedDetails);
        saveBar.add(band(hint("saved_help")));
        savedLists.getInputMap().put(KeyStroke.getKeyStroke("ENTER"),"open");
        savedLists.getActionMap().put("open",new AbstractAction(){
            public void actionPerformed(java.awt.event.ActionEvent e){actions.get("open").doClick();}
        });
        savedLists.addMouseListener(new java.awt.event.MouseAdapter(){
            @Override public void mouseClicked(java.awt.event.MouseEvent e){
                if(e.getClickCount()!=2||!SwingUtilities.isLeftMouseButton(e))return;
                int index=savedLists.locationToIndex(e.getPoint());
                if(index>=0&&savedLists.getCellBounds(index,index).contains(e.getPoint()))
                    actions.get("open").doClick();
            }
        });
        top.add(Box.createVerticalStrut(10));top.add(downloadBar);
        top.add(Box.createVerticalStrut(10));top.add(saveBar);
        Component controls=topAligned(top);
        controls.setPreferredSize(new Dimension(374,400));
        listing.add(controls,BorderLayout.EAST);pages.add(listing,"results");
        JPanel updates=card(),storage=card(),computer=card(),duplicates=card();
        updates.add(band(section("schedule","entry_time")));line(updates,auto);
        updates.add(band(scheduleHint("auto_help")));
        for(int i=0;i<7;i++){
            var b=new JToggleButton(tr("weekday_"+i),true){
                @Override protected void paintComponent(Graphics g){
                    ((Graphics2D)g).setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(getModel().isRollover()?getBackground().brighter():getBackground());
                    g.fillRoundRect(0,0,getWidth(),getHeight(),17,17);
                    g.setColor(isFocusOwner()?INK:isSelected()?ACCENT:EDGE);
                    g.drawRoundRect(1,1,getWidth()-3,getHeight()-3,17,17);
                    super.paintComponent(g);
                }
            };
            weekdays[i]=b;b.setContentAreaFilled(false);b.setOpaque(false);
            b.setRolloverEnabled(true);b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            b.setFont(BOLD);b.setFocusPainted(false);
            b.setBorder(new EmptyBorder(6,2,6,2));
            b.addItemListener(e->{b.setBackground(b.isSelected()?ACTIVE:BG);b.setForeground(b.isSelected()?ACCENT:FAINT);});
            b.setForeground(ACCENT);b.setBackground(ACTIVE);
            b.addActionListener(e->{
                if(Arrays.stream(weekdays).noneMatch(AbstractButton::isSelected))b.setSelected(true);
            });
        }
        updates.add(band(label(tr("schedule_days"),INK,16)));
        updates.add(band(weekdays));
        for(int n=0;n<96;n++){
            String t=String.format(Locale.ROOT,"%02d:%02d",n/4,n%4*15);
            startAt.addItem(t);endAt.addItem(t);
        }
        for(int minutes:WindowsSchedule.PERIODS)period.addItem(tr("period_"+minutes));
        period.setSelectedIndex(1);
        for(var choice:List.of(startAt,endAt,period,months,density)){
            styleChoice(choice);
            var renderer=new DefaultListCellRenderer();renderer.setHorizontalAlignment(SwingConstants.CENTER);
            choice.setRenderer(renderer);
        }
        updates.add(band(label(tr("start_time"),INK,16),startAt,label(tr("end_time"),INK,16),endAt));
        updates.add(band(scheduleHint("window_help")));
        updates.add(band(label(tr("interval"),INK,16),period));
        var editor=((JSpinner.DefaultEditor)days.getEditor()).getTextField();
        editor.setFont(BOLD);editor.setBackground(BG);editor.setForeground(INK);editor.setCaretColor(INK);
        editor.setHorizontalAlignment(JTextField.CENTER);days.setPreferredSize(new Dimension(84,34));
        var updateModel=(SpinnerDateModel)updateFrom.getModel();
        updateModel.setStart(Date.from(LocalDate.ofEpochDay(0).atStartOfDay(ZoneId.systemDefault()).toInstant()));
        updateModel.setEnd(Date.from(LocalDate.of(9999,12,31).atTime(23,59,59).atZone(ZoneId.systemDefault()).toInstant()));
        line(updates,fixedStart);
        rollingRow=band(label(tr("days"),INK,16),days);
        updates.add(rollingRow);updates.add(fixedRow);updates.add(fixedHebrewRow);
        fixedStart.addItemListener(e->updateRange());
        updateFrom.addChangeListener(e->updateRange());
        updateRange();
        storage.add(band(section("storage","entry_folder")));
        storage.add(band(button("choose")));folder.setHorizontalAlignment(SwingConstants.CENTER);
        storage.add(band(folder));
        storage.add(Box.createVerticalStrut(12));
        storage.add(band(label(tr("monthly_folders"),INK,16),months));
        storage.add(band(scheduleHint("months_help")));
        JLabel example=label(" ",ACCENT,15);
        example.setHorizontalAlignment(SwingConstants.RIGHT);
        Runnable updateExample=()->{
            var selected=WindowsMonths.values()[months.getSelectedIndex()];
            example.setText(selected==WindowsMonths.NONE?" ":tr("month_example",selected.folder(System.currentTimeMillis())));
            storage.revalidate();storage.repaint();
        };
        months.addActionListener(e->updateExample.run());
        storage.add(band(example));updateExample.run();
        computer.add(band(section("computer","nav_settings")));line(computer,startup);
        duplicates.add(band(section("filtering","entry_shield")));line(duplicates,filter);
        duplicates.add(band(scheduleHint("duplicate_help")));
        line(duplicates,exactGroups);line(duplicates,preferSmaller);
        filter.addItemListener(e->{
            exactGroups.setEnabled(filter.isSelected());preferSmaller.setEnabled(filter.isSelected());

        });

        JPanel appearance=card();appearance.add(band(section("appearance","entry_theme")));
        line(appearance,hebrewDates);
        density.setSelectedIndex(1);
        appearance.add(band(label(tr("row_density"),INK,16),density));
        appearance.add(band(scheduleHint("dates_help")));
        limits(WindowsLimits.DEFAULT);
        limitField(duplicates,"limit_file",maximumMb);limitField(duplicates,"defer_file",deferMb);
        duplicates.add(band(scheduleHint("words_help")));input(excluded);duplicates.add(band(excluded));
        duplicates.add(band(button("apply_filters")));
        JPanel packages=card();
        packages.add(band(section("archive_options","entry_archive")));
        line(packages,archives);line(packages,unpack);line(packages,removeZip);
        packages.add(band(scheduleHint("archive_help")));
        archiveControls();
        JPanel reference=card();reference.add(band(section("reference_section","entry_folder_scan")));
        line(reference,compareBytes);
        reference.add(band(scheduleHint("reference_note")));
        reference.add(band(scheduleHint("reference_fallback")));
        referenceStatus.setHorizontalAlignment(SwingConstants.RIGHT);reference.add(band(referenceStatus));
        reference.add(band(button("scan_reference"),button("stop_reference"),button("clear_reference")));
        referenceBusy(false);
        JPanel quota=card();quota.add(band(section("quota","entry_network_quota")));
        usageLine.setHorizontalAlignment(SwingConstants.RIGHT);quota.add(band(usageLine));
        limitField(quota,"daily_limit",dailyMb);
        quota.add(quotaPresets(dailyMb,100,500,1024,2048));
        limitField(quota,"monthly_limit",monthlyMb);
        quota.add(quotaPresets(monthlyMb,1024,5120,10240,20480));
        limitField(quota,"reset_limit",resetDay);
        quota.add(band(scheduleHint("quota_hint")));quota.add(band(button("apply_quota")));
        JPanel catalogPanel=card();
        catalogPanel.add(band(section("catalog_options","action_refresh")));
        catalogPanel.add(band(label(tr("current_desktop",tr("desktop_version")),FAINT,15)));
        catalogPanel.add(band(button("desktop_check")));
        catalogDate.setHorizontalAlignment(SwingConstants.RIGHT);
        catalogPanel.add(band(catalogDate));
        line(catalogPanel,dailyCatalog);
        catalogPanel.add(band(scheduleHint("daily_catalog_help")));
        catalogPanel.add(band(button("check_catalog")));
        catalogPanel.add(Box.createVerticalStrut(12));
        catalogPanel.add(band(section("backup","action_bookmark")));
        catalogPanel.add(band(button("export_settings"),button("import_settings")));
        catalogPanel.add(band(button("export_lists"),button("import_lists")));
        catalogPanel.add(band(scheduleHint("backup_hint")));
        JPanel menu=new JPanel(new GridLayout(0,1,0,5));menu.setOpaque(false);
        preferencePages.setOpaque(false);
        preference(menu,"schedule","entry_time",updates);
        preference(menu,"storage","entry_folder",storage);
        preference(menu,"filtering","entry_shield",duplicates);
        preference(menu,"reference_section","entry_folder_scan",reference);
        preference(menu,"archive_options","entry_archive",packages);
        preference(menu,"quota","entry_network_quota",quota);
        preference(menu,"appearance","entry_theme",appearance);
        preference(menu,"computer","nav_settings",computer);
        preference(menu,"catalog_options","action_refresh",catalogPanel);
        preference(menu,"guide","entry_info",guide());
        JPanel settings=new JPanel(new BorderLayout(15,0));settings.setOpaque(false);
        settingsScroll=(JScrollPane)topAligned(preferencePages);
        settings.add(settingsScroll);settings.add(topAligned(menu),BorderLayout.EAST);
        settings.getComponent(1).setPreferredSize(new Dimension(268,380));
        pages.add(settings,"settings");
        JPanel src=column();
        src.add(band(section("sources_caption","nav_sources")));
        JPanel grid=new JPanel(new GridLayout(0,1,10,10));grid.setOpaque(false);
        grid.setComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
        for(String key:List.of("nigun","news","shmil","bot")){
            JCheckBox box=check(key);box.setSelected(true);sources.put(key,box);
            JPanel source=card();
            JLabel sourceTitle=section(key,switch(key){case "nigun"->"source_wave";case "bot"->"source_spark";default->"track_note";});
            box.getAccessibleContext().setAccessibleName(box.getText());box.setText("");
            sourceTitle.setLabelFor(box);
            JPanel header=new JPanel(new BorderLayout());header.setOpaque(false);
            header.add(sourceTitle,BorderLayout.EAST);header.add(box,BorderLayout.WEST);
            sourceTitle.addMouseListener(new java.awt.event.MouseAdapter(){public void mouseClicked(java.awt.event.MouseEvent e){box.doClick();}});
            source.add(band(header));
            JLabel state=label("",FAINT,14);state.setHorizontalAlignment(SwingConstants.RIGHT);
            Runnable update=()->state.setText(tr(box.isSelected()?"enabled_source":"disabled_source"));
            box.addItemListener(e->update.run());update.run();
            JLabel total=label(tr("source_count",0),ACCENT,14);
            sourceTotals.put(key,total);
            source.add(band(state,total));
            JButton browse=actionButton("view_source",false);sourceActions.put(key,browse);
            browse.addActionListener(e->browse(key));
            source.add(band(browse));grid.add(source);
        }
        src.add(grid);
        JPanel ordering=card();
        ordering.add(band(section("preferred_source","entry_switch_source")));
        ordering.add(band(scheduleHint("priority_help")));
        for(int i=0;i<4;i++){
            int slot=i;
            var choice=new JComboBox<>(preferenceKeys.stream().map(WindowsView::tr).toArray(String[]::new));
            styleChoice(choice);
            var renderer=new DefaultListCellRenderer();renderer.setHorizontalAlignment(SwingConstants.CENTER);
            choice.setRenderer(renderer);
            String rankLabel=tr("priority_slot",slot+1);
            choice.getAccessibleContext().setAccessibleName(rankLabel);
            ranks.add(choice);
            choice.addActionListener(e->rank(slot));
            ordering.add(band(label(rankLabel,INK,16),choice));
        }
        src.add(Box.createVerticalStrut(10));src.add(ordering);src.add(band(hint("format")));
        JPanel sourcePage=new JPanel(new BorderLayout(14,0));sourcePage.setOpaque(false);
        Component sourceControls=topAligned(src);sourceControls.setPreferredSize(new Dimension(388,400));
        sourcePage.add(sourceControls,BorderLayout.EAST);
        JPanel browser=card();browser.setLayout(new BorderLayout(8,8));
        browseTitle.setHorizontalAlignment(SwingConstants.RIGHT);
        browser.add(browseTitle,BorderLayout.NORTH);
        JTable latest=songTable(sourceRows);
        density.addActionListener(e->{
            int height=new int[]{88,96,116}[density.getSelectedIndex()];
            latest.setRowHeight(height);results.setRowHeight(height);
        });
        latest.setRowHeight(96);latest.setShowGrid(false);latest.setIntercellSpacing(new Dimension());
        latest.setOpaque(false);latest.setTableHeader(null);
        latest.setDefaultRenderer(Object.class,new WindowsSongCard());
        while(latest.getColumnCount()>1)latest.removeColumn(latest.getColumnModel().getColumn(1));
        ToolTipManager.sharedInstance().registerComponent(latest);
        JScrollPane latestScroll=scroll(latest);latestScroll.getViewport().setOpaque(false);latestScroll.setOpaque(false);
        latestScroll.getVerticalScrollBar().setUnitIncrement(48);
        latest.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        for(String key:List.of("play","download_track")){
            latest.getInputMap().put(KeyStroke.getKeyStroke(key.equals("play")?"ENTER":"control D"),key);
            latest.getActionMap().put(key,new AbstractAction(){
                public void actionPerformed(java.awt.event.ActionEvent e){
                    int n=latest.getSelectedRow();if(n>=0)trackAction.accept(sourceRows.tracks.get(n),key);
                }
            });
        }
        browser.add(latestScroll);sourcePage.add(browser);
        browse(sourceKey);pages.add(sourcePage,"sources");
        JPanel lib=new JPanel(new BorderLayout(0,10));lib.setOpaque(false);
        JPanel summary=card(new Color(0x173735),new Color(0x202c42));
        libraryCount.setHorizontalAlignment(SwingConstants.RIGHT);
        scanInfo.setHorizontalAlignment(SwingConstants.RIGHT);
        summary.add(band(libraryCount,button("scan_folder"),button("stop_scan"),button("detach_folder")));
        actions.get("stop_scan").setVisible(false);actions.get("detach_folder").setVisible(false);
        summary.add(band(scanInfo));
        scanInfo.setText(tr("scan_help"));
        copiesOnly.setVisible(false);
        copiesOnly.addActionListener(e->filterLibrary());
        summary.add(band(section("filter_files","nav_library"),copiesOnly));
        input(libraryQuery);summary.add(band(libraryQuery));lib.add(summary,BorderLayout.NORTH);
        onText(libraryQuery,this::filterLibrary);
        filterLibrary();
        // A variable cell width makes Swing measure every file on every keystroke.
        library.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        library.setFixedCellWidth(800);library.setFixedCellHeight(82);
        JPanel fileCard=listCard();
        JLabel fileName=label("",INK,16),filePath=label("",FAINT,14);
        fileName.setIcon(icon("track_note","b69fff",20));
        fileName.setHorizontalTextPosition(SwingConstants.LEFT);
        for(JLabel field:List.of(fileName,filePath)){
            field.putClientProperty("html.disable",Boolean.TRUE);
            field.setHorizontalAlignment(SwingConstants.RIGHT);
            fileCard.add(field);
        }
        library.setCellRenderer((list,value,index,selected,focus)->{
            String trackName=java.nio.file.Path.of(value).getFileName().toString();
            fileName.setText(this.duplicates.containsKey(value)?tr("copy_label",trackName):trackName);
            fileName.setForeground(selected?ACCENT:INK);
            filePath.setText(value);return fileCard;
        });
        library.setBackground(BG);library.setForeground(INK);library.setFont(BASE);
        JPanel libraryPages=new JPanel(new CardLayout());
        JScrollPane fileScroll=scroll(library);
        fileScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        fileScroll.getViewport().addChangeListener(e->{
            int w=fileScroll.getViewport().getExtentSize().width;
            if(w>0&&w!=library.getFixedCellWidth())library.setFixedCellWidth(w);
        });
        libraryPages.add(fileScroll,"files");
        JPanel empty=card();JLabel missing=label(tr("empty_library"),FAINT,16);
        missing.setHorizontalAlignment(SwingConstants.CENTER);empty.add(band(missing));libraryPages.add(topAligned(empty),"empty");
        libraryPages.setOpaque(false);
        Runnable change=()->((CardLayout)libraryPages.getLayout()).show(libraryPages,library.getModel().getSize()==0?"empty":"files");
        library.addPropertyChangeListener("model",e->{
            missing.setText(tr(files.isEmpty()?"empty_library":"empty"));change.run();
        });change.run();
        lib.add(libraryPages,BorderLayout.CENTER);
        JButton openFolder=button("open_folder");openFolder.setVisible(false);
        JButton playFile=button("play_file");
        JPanel fileActions=band(openFolder,playFile,button("recycle_copy"));
        updateRecycle();
        fileActions.setVisible(false);
        library.addListSelectionListener(e->{
            boolean active=library.getSelectedIndex()>=0;
            updateRecycle();openFolder.setVisible(active);fileActions.setVisible(active);
        });
        lib.add(fileActions,BorderLayout.SOUTH);pages.add(lib,"library");
        applyComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);
        busy(false);showScreen("home");
    }
    static JPanel band(Component...parts){
        JPanel p=new JPanel(new GridLayout(1,0,6,0){
            @Override public void layoutContainer(Container parent){
                var visible=Arrays.stream(parent.getComponents()).filter(Component::isVisible).toList();
                if(visible.isEmpty())return;
                int n=visible.size(),width=(parent.getWidth()-6*(n-1))/n;
                for(int i=0;i<n;i++)visible.get(i).setBounds(parent.getWidth()-width-i*(width+6),0,width,parent.getHeight());
            }
        });
        p.setOpaque(false);
        for(var part:parts)p.add(part);
        JPanel wrap=new JPanel(new BorderLayout());wrap.setOpaque(false);
        wrap.setBorder(new EmptyBorder(4,3,4,3));wrap.add(p);
        return wrap;
    }
    static Component topAligned(JPanel card){
        JPanel content=new JPanel(new BorderLayout());content.setOpaque(false);content.add(card,BorderLayout.NORTH);
        JScrollPane viewport=scroll(content);
        viewport.setViewport(new JViewport(){
            @Override public void doLayout(){
                if(getView()==null)return;
                int width=getWidth(),height=Math.max(getHeight(),getView().getPreferredSize().height);
                setViewSize(new Dimension(width,height));
                int y=Math.min(getViewPosition().y,height-getHeight());
                setViewPosition(new Point(0,Math.max(0,y)));
            }
        });
        viewport.getViewport().setBackground(BG);
        viewport.setViewportView(content);
        viewport.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        viewport.getVerticalScrollBar().setUnitIncrement(24);
        return viewport;
    }
    static JLabel scheduleHint(String key){
        JLabel text=label(tr(key),FAINT,14);
        text.setHorizontalAlignment(SwingConstants.RIGHT);
        return text;
    }
    static JLabel hint(String name){
        JLabel text=label("<html><div style='width:240px;text-align:right'>"+tr(name)+"</div></html>",FAINT,14);
        text.setHorizontalAlignment(SwingConstants.RIGHT);
        text.setComponentOrientation(ComponentOrientation.RIGHT_TO_LEFT);return text;
    }
    static JScrollPane scroll(Component c){JScrollPane sc=new JScrollPane(c);sc.setBorder(null);sc.setViewportBorder(null);
        var bar=sc.getVerticalScrollBar();bar.setPreferredSize(new Dimension(9,0));
        bar.setUI(new javax.swing.plaf.basic.BasicScrollBarUI(){
            protected JButton createDecreaseButton(int direction){JButton b=new JButton();b.setPreferredSize(new Dimension(0,0));return b;}
            protected JButton createIncreaseButton(int direction){return createDecreaseButton(direction);}
            protected void paintTrack(Graphics g,JComponent c,Rectangle r){g.setColor(BG);g.fillRect(r.x,r.y,r.width,r.height);}
            protected void paintThumb(Graphics g,JComponent c,Rectangle r){g.setColor(EDGE);g.fillRoundRect(r.x+1,r.y,r.width-3,r.height,6,6);}
        });
        sc.getViewport().setBackground(BG);return sc;}
    void showSaved(List<String> names){
        savedLists.setListData(names.toArray(String[]::new));savedDetails.setVisible(!names.isEmpty());
        if(!names.isEmpty())savedLists.setSelectedIndex(0);
        savedLists.setVisibleRowCount(Math.max(1,Math.min(3,names.size())));
        savedChoices.setPreferredSize(new Dimension(310,savedLists.getVisibleRowCount()*savedLists.getFixedCellHeight()));
        // Invalidate both nested BoxLayouts before the outer scroll pane
        // asks for the expanded height, including on the first opening.
        savedDetails.invalidate();
        saveBar.invalidate();
        saveBar.getParent().invalidate();
        saveBar.revalidate();saveBar.repaint();
        if(!names.isEmpty())SwingUtilities.invokeLater(this::revealSaved);
    }
    void revealSaved(){
        if(savedDetails.isVisible()&&saveBar.isVisible())
            savedDetails.scrollRectToVisible(new Rectangle(0,0,savedDetails.getWidth(),savedDetails.getHeight()));
    }
    void catalogVerified(long timestamp){
        String date=timestamp<=0?tr("no_catalog"):tr("catalog",java.time.Instant.ofEpochMilli(timestamp)
                .atZone(WindowsCatalog.ZONE).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")));
        homeCatalog.setText(date);
        version.setText(date);
        catalogDate.setText(date);
    }
    void automatic(boolean enabled){
        updateMode.setText(tr(enabled?"auto_mode":"manual_mode"));
        actions.get("auto_toggle").setText(tr(enabled?"pause_auto":"auto_toggle"));
        actions.get("update_now").setVisible(!enabled);
    }
    void busy(boolean value){
        activity.setText(tr(value?"busy_state":"idle_state"));
        actions.get("stop").setVisible(value);
        for(String key:List.of("update_now","refresh","find","select","all","retry","check_catalog"))
            actions.get(key).setEnabled(!value);
        downloadBar.setVisible(value||(screen.equals("journal")&&showCompleted?history.getModel().getSize():rows.getRowCount())>0);
        downloadBar.revalidate();downloadBar.repaint();
    }
    void mode(boolean range){
        dates=range;criteria.show(searchFields,range?"range":"name");for(String key:List.of("by_name","by_date")){
            boolean active=range==key.equals("by_date");
            actions.get(key).setBackground(active?ACTIVE:BG);actions.get(key).setForeground(active?ACCENT:FAINT);
        }
    }
    void showScreen(String key){
        screen=key;boolean home=key.equals("home"),search=key.equals("search");
        brand.setVisible(home);version.setVisible(!home);
        if(key.equals("settings"))openSection("schedule");
        boolean journal=key.equals("journal");
        actions.get("select").setVisible(!journal);actions.get("all").setVisible(!journal);
        actions.get("retry").setVisible(journal);
        actions.get("play_history").setVisible(false);
        showCompleted=false;
        journalTools.setVisible(journal);sortBar.setVisible(search);quick.setVisible(home);filters.setVisible(search);saveBar.setVisible(search);
        heading.setText(tr(home?"app":key));
        subtitle.setText(tr("intro_"+key));
        resultHeading.setText(tr(journal?"failures":home?"recent":"search_results"));
        var symbol=icon(journal?"nav_journal":home?"entry_download":"nav_search","b69fff",22);
        resultHeading.setIcon(symbol);emptyState.setIcon(symbol);
        emptyState.setText(tr(journal?"no_failures":home?"empty":"search_empty"));
        navigation.forEach((name,b)->{b.setIcon(icon("nav_"+name,name.equals(key)?"b69fff":"b6c1cf",22));b.setForeground(name.equals(key)?ACCENT:FAINT);b.setBackground(name.equals(key)?ACTIVE:PANEL);});
        if(journal)filterFailures();
        screens.show(pages,home||search||journal?"results":key);revalidate();repaint();
    }
    static final class Table extends AbstractTableModel{
        boolean hebrew;
        List<Track> tracks=List.of();
        final String[] fields={"title","artist","date","source","size"};
        public int getColumnCount(){return fields.length;}
        public int getRowCount(){return tracks.size();}
        public String getColumnName(int col){return tr(fields[col]);}
        public Object getValueAt(int n,int col){
            Track t=tracks.get(n);
            return switch(col){
                case 0->t.title();case 1->t.artist();case 2->t.date()>0?WindowsMonths.date(LocalDate.parse(t.day()),hebrew):"";case 3->tr(t.source());
                default->t.bytes()>0?String.format(Locale.ROOT,"%.1f MB",t.bytes()/1048576d):"—";
            };
        }
    }
}
