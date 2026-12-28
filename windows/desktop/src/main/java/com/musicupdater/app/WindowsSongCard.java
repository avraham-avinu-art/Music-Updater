package com.musicupdater.app;

import java.awt.*;
import javax.swing.*;
import javax.swing.table.TableCellRenderer;
import static com.musicupdater.app.WindowsView.*;

final class WindowsSongCard extends JPanel implements TableCellRenderer {
    private boolean archive;
    private final JLabel title=label("",INK,17),meta=label("",FAINT,14),source=label("",new Color(0x68dfcd),14);
    private boolean selected,focused;
    private final Icon play=icon("action_play","b69fff",20),download=icon("entry_download","b69fff",20);
    static String hit(int x,int y,int height){
        if(y<height-49||y>height-11)return "";
        if(x>=12&&x<50)return "download_track";
        if(x>=60&&x<98)return "play";
        return "";
    }
    private void action(Graphics g,Icon icon,int x,int y){
        g.setColor(BG);g.fillRoundRect(x,y,37,37,15,15);
        g.setColor(EDGE);g.drawRoundRect(x,y,37,37,15,15);
        icon.paintIcon(this,g,x+9,y+9);
    }
    WindowsSongCard(){
        setLayout(new BorderLayout());setOpaque(false);
        setBorder(new javax.swing.border.EmptyBorder(12,18,12,52));
        for(JLabel line:new JLabel[]{title,meta,source})line.setHorizontalAlignment(SwingConstants.RIGHT);
        add(title,BorderLayout.NORTH);add(meta,BorderLayout.CENTER);add(source,BorderLayout.SOUTH);
    }
    public Component getTableCellRendererComponent(JTable table,Object value,boolean active,boolean focus,int row,int column){
        selected=active;focused=focus;
        var model=(WindowsView.Table)table.getModel();
        int n=table.convertRowIndexToModel(row);
        var t=model.tracks.get(n);
        archive=t.archive();
        String artist=t.artist();
        title.putClientProperty("html.disable",Boolean.TRUE);
        title.setText(artist.isBlank()||t.title().contains(artist)?t.title():artist+" – "+t.title());
        String date=model.getValueAt(n,2).toString();
        var fields=new java.util.ArrayList<String>();
        if(archive)fields.add(tr("zip_type"));
        if(!date.isBlank())fields.add(date);
        if(t.bytes()>0)fields.add(model.getValueAt(n,4).toString());
        if(t.durationMs()>0){
            long sec=Math.round(t.durationMs()/1000.0);
            fields.add(String.format(java.util.Locale.ROOT,"%d:%02d",sec/60,sec%60));
        }
        meta.setText("\u200e"+String.join(" • ",fields));
        source.setText(tr("source")+": "+tr(t.source()));
        return this;
    }
    @Override protected void paintComponent(Graphics g){
        doLayout();
        int w=getWidth(),h=getHeight();
        g.setColor(selected?ACTIVE:PANEL);g.fillRoundRect(1,4,w-3,h-9,26,26);
        g.setColor(focused||selected?ACCENT:EDGE);g.drawRoundRect(1,4,w-3,h-9,26,26);
        action(g,download,12,h-49);if(!archive)action(g,play,60,h-49);
        g.setColor(ACCENT);int x=w-36,y=17;
        Graphics2D pen=(Graphics2D)g.create();pen.setStroke(new BasicStroke(2));
        pen.drawRoundRect(x,y,17,17,3,3);
        if(selected)pen.drawPolyline(new int[]{x+3,x+7,x+14},new int[]{y+8,y+12,y+4},3);
        pen.dispose();
    }
}
