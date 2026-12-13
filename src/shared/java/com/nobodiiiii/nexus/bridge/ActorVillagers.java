package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** Native professions, trade stacks and economics across the two villager formats. */
final class ActorVillagers {
    private static final Pattern STOCK_ID = Pattern.compile("minecraft:[a-z0-9_./-]+");
    private static final String[] TRADE_ITEMS = {"buy", "buyB", "sell"};

    private static final String ARCHIVE = "@villager";
    private static final String[][] CAREERS = {
        {"farmer","fisherman","shepherd","fletcher"}, {"librarian","cartographer"},
        {"cleric"}, {"armorer","weaponsmith","toolsmith"}, {"butcher","leatherworker"}, {"nitwit"}
    };
    private static final String[] LEGACY_NAMES = {"farmer","librarian","priest","smith","butcher","nitwit"};
    private static final int[] XP = {0,10,70,150,250};
    private static final List<String> ECONOMY = Arrays.asList("xp","priceMultiplier","demand","specialPrice","rewardExp");
    private static final List<String> MODERN_FIELDS = Arrays.asList("VillagerData","Xp","Brain","Gossips",
            "RestocksToday","LastRestock","LastGossipDecay","FoodLevel","Inventory");
    private static final List<String> LEGACY_FIELDS = Arrays.asList("Profession","ProfessionName","Career","CareerLevel");

    private ActorVillagers() {}

    static boolean applies(String type) {
        return "minecraft:villager".equals(type);
    }

    static boolean requiredField(String type, String key) {
        return applies(type) && (LEGACY_FIELDS.contains(key) || MODERN_FIELDS.contains(key) || "Offers".equals(key));
    }

    static void project(String source, String target, SnbtFields nativeSource, SnbtFields data, SnbtFields carry)
            throws IOException {
        boolean before=modern(source), after=modern(target);
        SnbtFields archive=carry.compound(ARCHIVE);
        String profession;
        int level;
        if (before) {
            SnbtFields profile=data.compound("VillagerData");
            profession=profile.get("profession");
            level=profile.integer("level",0);
            if (!STOCK_ID.matcher(profile.get("type")).matches() || !STOCK_ID.matcher(profession).matches()
                    || level<1 || level>5) throw new IOException("Unverified villager profession or type");
            for(String key:Arrays.asList("Xp","RestocksToday"))
                if(data.has(key) && !integer(data,key,0))throw new IOException("Invalid villager "+key);
            if(after)return;
            archive=new SnbtFields();
            for(String key:MODERN_FIELDS)archive.raw(key,data.raw(key));
            if(data.has("Inventory") && !SnbtFields.list(data.raw("Inventory")).isEmpty())
                throw new IOException("Villager with internal inventory requires native brain and item layout");
            for(String key:MODERN_FIELDS)data.remove(key);
        } else {
            int group=data.integer("Profession",-1);
            int career="1.7.10".equals(source)?1:Math.max(1,data.integer("Career",1));
            if(group<0 || group>=CAREERS.length || group==5 && "1.7.10".equals(source)
                    || career>CAREERS[group].length || data.has("ProfessionName")
                    && !("minecraft:"+LEGACY_NAMES[group]).equals(data.get("ProfessionName")))
                throw new IOException("No portable legacy villager profession");
            profession="minecraft:"+CAREERS[group][career-1];
            level=Math.max(1,data.integer("CareerLevel",1));
            if(level>5)throw new IOException("Legacy villager career exceeds the modern level range");
            for(String key:LEGACY_FIELDS)data.remove(key);
        }
        boolean sameProfile=!before && archive.has("witness") && equivalent(profile(nativeSource),archive.compound("witness"));
        if(after) {
            SnbtFields profile=sameProfile?archive.compound("VillagerData"):new SnbtFields();
            if(!sameProfile) {
                profile.put("profession",profession);
                profile.number("level",level);
                profile.put("type","minecraft:plains");
            }
            data.raw("VillagerData",profile.toString());
            data.number("Xp",XP[level-1]);
            if(sameProfile)for(String key:MODERN_FIELDS)if(archive.has(key))data.raw(key,archive.raw(key));
        } else {
            boolean oldest="1.7.10".equals(target);
            int[] legacy=legacyProfession(profession,oldest);
            data.number("Profession",legacy[0]);
            if(!oldest) {
                data.number("Career",legacy[1]);
                data.number("CareerLevel",level);
            }
            if(!archive.empty())archive.raw("witness",profile(data).toString());
        }

        List<SnbtFields> originals=recipes(nativeSource), projected=recipes(data);
        List<SnbtFields> archived=recipes(archive);
        List<SnbtFields> retained=new ArrayList<>();
        for(int i=0;i<projected.size();i++) {
            SnbtFields recipe=projected.get(i);
            SnbtFields saved=i<archived.size()?archived.get(i):new SnbtFields();
            boolean sameTrade=sameProfile && saved.has("witness")
                    && equivalent(trade(originals.get(i)),saved.compound("witness"));
            if(before) {
                saved=new SnbtFields();
                for(String key:ECONOMY)saved.raw(key,recipe.raw(key));
            }
            if(!after) {
                if(recipe.has("buyB") && recipe.compound("buyB").integer("Count",0)==0)recipe.remove("buyB");
                for(String key:ECONOMY)
                    if(!"rewardExp".equals(key) || "1.7.10".equals(target))recipe.remove(key);
                if(before || sameTrade) saved.raw("witness",trade(recipe).toString());
                else saved=new SnbtFields();
                retained.add(saved);
            } else {
                if(sameTrade) for(String key:ECONOMY) if(saved.has(key))recipe.raw(key,saved.raw(key));
                if(!recipe.has("xp"))recipe.number("xp",1);
                if(!recipe.has("priceMultiplier"))recipe.raw("priceMultiplier","0.0f");
            }
        }
        if(data.has("Offers"))setRecipes(data,projected);
        if(after || archive.empty())carry.remove(ARCHIVE);
        else {
            setRecipes(archive,retained);
            carry.raw(ARCHIVE,archive.toString());
        }
    }

    private static int[] legacyProfession(String profession,boolean oldest) throws IOException {
        for(int group=0;group<CAREERS.length;group++)
            for(int career=0;career<CAREERS[group].length;career++)
                if(("minecraft:"+CAREERS[group][career]).equals(profession)
                        && (!oldest || group<5 && career==0))return new int[]{group,career+1};
        throw new IOException("No legacy profession equivalent for "+profession);
    }

    private static SnbtFields profile(SnbtFields player) {
        SnbtFields result=new SnbtFields();
        for(String key:LEGACY_FIELDS)if(!"ProfessionName".equals(key))result.raw(key,player.raw(key));
        return result;
    }

    private static SnbtFields trade(SnbtFields recipe) throws IOException {
        SnbtFields witness=recipe.copy();
        for(String key:ECONOMY)witness.remove(key);
        if(witness.has("buyB") && witness.compound("buyB").integer("Count",0)==0)witness.remove("buyB");
        return witness;
    }

    private static boolean equivalent(SnbtFields left,SnbtFields right) throws IOException {
        if(!left.keys().equals(right.keys()))return false;
        for(String key:left.keys()) {
            String a=left.raw(key), b=right.raw(key);
            if(a.startsWith("{") && b.startsWith("{")) {
                if(!equivalent(left.compound(key),right.compound(key)))return false;
            } else if(!a.equals(b) && !left.get(key).equals(right.get(key)))return false;
        }
        return true;
    }

    private static List<SnbtFields> recipes(SnbtFields data) throws IOException {
        List<SnbtFields> result=new ArrayList<>();
        if(!data.has("Offers"))return result;
        SnbtFields offers=data.compound("Offers");
        if(!offers.keys().equals(Collections.singleton("Recipes")))throw new IOException("Unknown villager offer layout");
        for(String row:SnbtFields.list(offers.raw("Recipes")))result.add(SnbtFields.parse(row));
        return result;
    }

    private static void setRecipes(SnbtFields data,List<SnbtFields> recipes) {
        StringJoiner items=new StringJoiner(",","[","]");
        for(SnbtFields recipe:recipes)items.add(recipe.toString());
        SnbtFields offers=new SnbtFields();
        offers.raw("Recipes",items.toString());
        data.raw("Offers",offers.toString());
    }

    static void mapOffers(SnbtFields data, ActorEquipment.StackMapper mapper) throws IOException {
        if (!data.has("Offers")) return;
        SnbtFields offers = data.compound("Offers");
        if (!offers.has("Recipes")) throw new IOException("Missing villager recipes");
        StringJoiner recipes = new StringJoiner(",", "[", "]");
        for (String raw : SnbtFields.list(offers.raw("Recipes"))) {
            SnbtFields offer = SnbtFields.parse(raw);
            Set<String> keys = new HashSet<>(ECONOMY);
            keys.addAll(Arrays.asList("buy","buyB","sell","uses","maxUses"));
            if(!keys.containsAll(offer.keys()))throw new IOException("Unverified villager recipe fields");
            for (String key : TRADE_ITEMS) {
                if (!offer.has(key) && "buyB".equals(key)) continue;
                SnbtFields stack = offer.compound(key);
                if (!"buyB".equals(key) && (stack.empty() || stack.integer("Count", 0) <= 0))
                    throw new IOException("Missing required villager trade stack " + key);
                offer.raw(key, mapper.map(stack.toString()));
            }
            for (String key : Arrays.asList("uses", "maxUses", "xp")) if (offer.has(key) && !integer(offer, key, 0))
                throw new IOException("Invalid native villager recipe " + key);
            recipes.add(offer.toString());
        }
        offers.raw("Recipes", recipes.toString());
        data.raw("Offers", offers.toString());
    }

    private static boolean modern(String version) {
        return "1.16.5".equals(version) || "1.18.2".equals(version) || "1.20.1".equals(version);
    }

    private static boolean integer(SnbtFields fields, String key, int minimum) throws IOException {
        String raw = fields.raw(key);
        return raw != null && raw.matches("[-+]?[0-9]+") && fields.integer(key, -1) >= minimum;
    }
}
