package com.musicupdater.app;

import java.util.*;

/** Shared compiler for the public catalog and unstamped device observations. */
final class RecordingGroups {
    private static final class Edge {
        final Member left,right;
        final int score;
        Edge(Member a,Member b){
            left=a;right=b;
            score=CatalogDuplicateMatch.priority(a.song,b.song);
        }
    }
    private static final class Member {
        final Song song;
        final int number;
        MusicIdentity.Profile profile;
        private CatalogDuplicateMatch.Recording recording;
        private CatalogDuplicateMatch.Recording recording(){
            if(recording==null)recording=new CatalogDuplicateMatch.Recording(song.title,song.artist);
            return recording;
        }
        boolean matches(Member other){
            return CatalogDuplicateMatch.compatible(song,profile(),other.song,other.profile(),recording(),other.recording());
        }
        Member(Song s,int n){song=s;number=n;}
        MusicIdentity.Profile profile(){if(profile==null)profile=CatalogAnalysis.profile(song);return profile;}
    }
    private static final class Group {
        final int id;
        boolean prepared;
        final List<Member> members=new ArrayList<>();
        Group(int id){this.id=id;}
        boolean alias(Member incoming,Member conflict){
            if(members.size()<2)return false;
            List<Song> songs=new ArrayList<>(members.size());
            for(Member m:members)songs.add(m.song);
            return CatalogDuplicateMatch.literalAlias(incoming.song,incoming.profile(),conflict.song,songs);
        }
    }
    static final class Membership {
        final Song song;final int smart,exact;
        Membership(Song song,int smart,int exact){this.song=song;this.smart=smart;this.exact=exact;}
    }
    static List<Membership> compile(List<Song> input){
        return compile(input,Collections.emptyMap());
    }
    // Keep validated memberships atomic while comparing new files. A new
    // observation cannot bridge two separate reviewed or prepared groups.
    static List<Membership> compile(List<Song> input,Map<String,String> ready){
        return compile(input,ready,Collections.emptyMap());
    }
    // Historical groups start together, but can still join compatible peers.
    // Device stamps, unlike these anchors, already include explicit separations.
    static List<Membership> compile(List<Song> input,Map<String,String> ready,Map<String,String> anchors){
        return compile(input,ready,anchors,Collections.emptyMap());
    }
    static List<Membership> compile(List<Song> input,Map<String,String> ready,Map<String,String> anchors,
                                    Map<Song,MusicIdentity.Profile> profiles){
        return compile(input,ready,anchors,profiles,Collections.emptySet());
    }
    static List<Membership> compile(List<Song> input,Map<String,String> ready,Map<String,String> anchors,
                                    Map<Song,MusicIdentity.Profile> profiles,Set<String> outside){
        List<Member> records=new ArrayList<>(input.size());
        int n=0;
        for(Song song:input){
            Member member=new Member(song,++n);
            member.profile=profiles.get(song);
            records.add(member);
        }
        records.sort(Comparator.comparing((Member m)->m.song.id).thenComparing(m->m.song.source));
        // Exact keys are provider identity or checksum, never the title alone.

        Map<String,Group> exactIndex=new HashMap<>();
        Map<Member,Group> exactFor=new IdentityHashMap<>(),smartFor=new IdentityHashMap<>();
        for(Member member:records){
            List<String> keys=UpdateQueue.exactKeys(member.song);
            Group group=null;
            for(String key:keys){
                Group hit=exactIndex.get(key);
                if(hit==null || hit==group)continue;
                if(group==null){group=hit;continue;}
                // A provider ID and a checksum can join two previously independent sets.
                if(hit.members.size()>group.members.size()){Group swap=hit;hit=group;group=swap;}
                for(Member copy:hit.members){
                    group.members.add(copy);
                    exactFor.put(copy,group);
                    for(String alias:UpdateQueue.exactKeys(copy.song))exactIndex.put(alias,group);
                }
            }
            if(group==null){group=new Group(member.number);}
            group.members.add(member);exactFor.put(member,group);
            for(String key:keys)exactIndex.putIfAbsent(key,group);
        }
        exactIndex.clear();
        Map<String,Group> prepared=new HashMap<>();
        for(Member m:records){
            Group group=exactFor.get(m);
            String stamp=ready.get(m.song.id);
            if(stamp==null)continue;
            Group root=prepared.computeIfAbsent(stamp,key->new Group(group.id));
            root.prepared=true;
            for(Member copy:group.members)if(!smartFor.containsKey(copy)){
                root.members.add(copy);smartFor.put(copy,root);
            }
        }
        if(!anchors.isEmpty()){
            Map<String,Member> first=new HashMap<>();
            for(Member m:records){
                String stamp=anchors.get(PreparedDuplicates.basis(m.song));
                if(stamp==null)continue;
                Member other=first.putIfAbsent(stamp,m);
                Group a=smartFor.computeIfAbsent(m,k->new Group(exactFor.get(k).id));
                if(a.members.isEmpty()){
                    a.members.addAll(exactFor.get(m).members);
                    for(Member copy:a.members)smartFor.put(copy,a);
                }
                if(other==null)continue;
                Group b=smartFor.get(other);
                if(a==b)continue;
                b.members.addAll(a.members);
                for(Member copy:a.members)smartFor.put(copy,b);
            }
        }
        // With every member already anchored, every possible edge below
        // would be rejected by the prepared/prepared guard.
        if(anchors.isEmpty() && smartFor.size()==records.size())
            return memberships(records,smartFor,exactFor);
        // Rank pair evidence independently of source order. Only keep plausible
        // edges, and recheck every cross-pair before joining two components.
        Map<String,List<Member>> artists=new HashMap<>(),titles=new HashMap<>();
        List<Edge> edges=new ArrayList<>();
        // Member numbers are unique and 1-based. A generation stamp avoids
        // allocating two hash sets for every intersection of posting lists.
        int[] candidates=new int[records.size()+1];
        for(Member member:records){
            PageRead.checkpoint();
            Group initial=smartFor.get(member);
            if(initial==null){
                initial=exactFor.get(member);
                for(Member copy:initial.members)smartFor.put(copy,initial);
            }
            // Keep every exact and reviewed member for the final cross-pair
            // checks. Only omit postings already ruled out by the catalog.
            if(initial.prepared && outside.contains(member.song.id))continue;
            Set<String> ak=CatalogDuplicateMatch.artistKeys(member.song,member.profile());
            Set<String> tk=CatalogDuplicateMatch.titleKeys(member.song,member.profile());
            for(String k:ak)for(Member hit:artists.getOrDefault(k,Collections.emptyList()))
                candidates[hit.number]=member.number;
            for(String k:tk)for(Member other:titles.getOrDefault(k,Collections.emptyList())){
                if(candidates[other.number]!=member.number)continue;
                candidates[other.number]=0;
                Group opposite=smartFor.get(other);
                if(initial==opposite||initial.prepared&&opposite.prepared)continue;
                if(member.matches(other))
                    edges.add(new Edge(member,other));
            }
            for(String k:ak)artists.computeIfAbsent(k,key->new ArrayList<>()).add(member);
            for(String k:tk)titles.computeIfAbsent(k,key->new ArrayList<>()).add(member);
        }
        edges.sort(Comparator.comparingInt((Edge e)->-e.score)
                .thenComparing(e->e.left.song.id).thenComparing(e->e.right.song.id));
        for(Edge e:edges){
            Group a=smartFor.get(e.left),b=smartFor.get(e.right);
            if(a==b||a.prepared&&b.prepared||a.members.size()+b.members.size()>2&&!compatible(a,b))continue;
            if(a.members.size()<b.members.size()){Group tmp=a;a=b;b=tmp;}
            a.prepared|=b.prepared;
            a.members.addAll(b.members);
            for(Member m:b.members)smartFor.put(m,a);
        }
        return memberships(records,smartFor,exactFor);
    }
    private static List<Membership> memberships(List<Member> records,Map<Member,Group> smartFor,Map<Member,Group> exactFor){
        records.sort(Comparator.comparingInt(m->m.number));
        List<Membership> result=new ArrayList<>(records.size());
        for(Member member:records)result.add(new Membership(member.song,smartFor.get(member).id,exactFor.get(member).id));
        return result;
    }
    /** Strong matching is not transitive. Compare all pairs across two
     * groups so a missing year cannot bridge contradictory editions. */
    private static boolean compatible(Group a,Group b){
        for(Member left:a.members)for(Member right:b.members){
            if(!left.matches(right)
                    &&!a.alias(right,left)&&!b.alias(left,right))return false;
        }
        return true;
    }
}
