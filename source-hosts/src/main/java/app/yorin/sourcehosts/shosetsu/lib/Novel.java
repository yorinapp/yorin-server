// Adapted from https://gitlab.com/shosetsuorg/kotlin-lib (app/shosetsu/lib/Novel.kt).
// Copyright (C) the Shosetsu developers. GNU General Public License v3.0 or later.
// Changed for Yorin: written in Java with public fields as well as getters and setters, so a script may set
// `info.chapters = ...` as well as call `info:setChapters(...)`.
package app.yorin.sourcehosts.shosetsu.lib;

/** What Shosetsu's `Novel`, `NovelInfo` and `NovelChapter` constructors make in a script. */
public final class Novel {
    private Novel() {}

    /** A novel: a listing entry or its details. */
    public static final class Info {
        public String title = "";
        public String[] alternativeTitles = new String[0];
        public String link = "";
        public String imageURL = "";
        public String language = "";
        public String description = "";
        public Status status = Status.UNKNOWN;
        public String[] tags = new String[0];
        public String[] genres = new String[0];
        public String[] authors = new String[0];
        public String[] artists = new String[0];
        public Chapter[] chapters = new Chapter[0];
        public Integer chapterCount;
        public Integer wordCount;
        public Integer commentCount;
        public Integer viewCount;
        public Integer favoriteCount;

        public String getTitle() { return title; }
        public void setTitle(String v) { title = v; }
        public String[] getAlternativeTitles() { return alternativeTitles; }
        public void setAlternativeTitles(String[] v) { alternativeTitles = v; }
        public String getLink() { return link; }
        public void setLink(String v) { link = v; }
        public String getImageURL() { return imageURL; }
        public void setImageURL(String v) { imageURL = v; }
        public String getLanguage() { return language; }
        public void setLanguage(String v) { language = v; }
        public String getDescription() { return description; }
        public void setDescription(String v) { description = v; }
        public Status getStatus() { return status; }
        public void setStatus(Status v) { status = v; }
        public String[] getTags() { return tags; }
        public void setTags(String[] v) { tags = v; }
        public String[] getGenres() { return genres; }
        public void setGenres(String[] v) { genres = v; }
        public String[] getAuthors() { return authors; }
        public void setAuthors(String[] v) { authors = v; }
        public String[] getArtists() { return artists; }
        public void setArtists(String[] v) { artists = v; }
        public Chapter[] getChapters() { return chapters; }
        public void setChapters(Chapter[] v) { chapters = v; }
        public Integer getChapterCount() { return chapterCount; }
        public void setChapterCount(Integer v) { chapterCount = v; }
        public Integer getWordCount() { return wordCount; }
        public void setWordCount(Integer v) { wordCount = v; }
        public Integer getCommentCount() { return commentCount; }
        public void setCommentCount(Integer v) { commentCount = v; }
        public Integer getViewCount() { return viewCount; }
        public void setViewCount(Integer v) { viewCount = v; }
        public Integer getFavoriteCount() { return favoriteCount; }
        public void setFavoriteCount(Integer v) { favoriteCount = v; }
    }

    /** A chapter of a novel. */
    public static final class Chapter {
        public String release = "";
        public String title = "";
        public String link = "";
        public double order = 0.0;
        public Integer sourceId;

        public String getRelease() { return release; }
        public void setRelease(String v) { release = v; }
        public String getTitle() { return title; }
        public void setTitle(String v) { title = v; }
        public String getLink() { return link; }
        public void setLink(String v) { link = v; }
        public double getOrder() { return order; }
        public void setOrder(double v) { order = v; }
        public Integer getSourceId() { return sourceId; }
        public void setSourceId(Integer v) { sourceId = v; }
    }

    public enum Status {
        PUBLISHING("Publishing", 0), COMPLETED("Completed", 1), PAUSED("Paused", 2), UNKNOWN("Unknown", -1);

        public final String title;
        public final int key;

        Status(String title, int key) { this.title = title; this.key = key; }

        public static Status fromInt(int key) {
            switch (key) {
                case 0: return PUBLISHING;
                case 1: return COMPLETED;
                case 2: return PAUSED;
                default: return UNKNOWN;
            }
        }
    }

    /** How `getPassage` answers. Shosetsu names EPUB, PDF and Markdown too; they arrive as their numbers. */
    public enum ChapterType {
        STRING(0), HTML(1), EPUB(2), PDF(3), MARKDOWN(4);

        public final int key;

        ChapterType(int key) { this.key = key; }

        public static ChapterType valueOf(int key) {
            for (ChapterType t : values()) if (t.key == key) return t;
            return STRING;
        }
    }

    /** A list a source offers (`Listing(name, isIncrementing, getListing)`). */
    public static final class Listing {
        public final String name;
        public final boolean isIncrementing;
        public final org.luaj.vm2.LuaValue getListing;

        public Listing(String name, boolean isIncrementing, org.luaj.vm2.LuaValue getListing) {
            this.name = name;
            this.isIncrementing = isIncrementing;
            this.getListing = getListing;
        }

        public String getName() { return name; }
        public boolean isIncrementing() { return isIncrementing; }
    }
}
