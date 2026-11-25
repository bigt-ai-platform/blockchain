package net.bigtai.apps.data;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;

import net.bigtai.core.DataClass;
import net.bigtai.core.Utils;
import net.bigtai.utils.Base58;

public class IdentityData extends DataClass implements java.io.Serializable {

    /**
     * 
     */
    private static final long serialVersionUID = 1L;
    private String code = "p";
    private String identificationnumber;

    private byte[] signatureofholder;
    private byte[] photo;
    private byte[] machinereadable;
    // identity in English
    IdentityCore identityCoreEn = new IdentityCore();
    // original language UTF-8
    IdentityCore identityCore = new IdentityCore();

    public byte[] toByteArray() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(super.toByteArray());
            Utils.writeNBytesString(dos, code);
            Utils.writeNBytesString(dos, identificationnumber);
            Utils.writeNBytes(dos, signatureofholder);
            Utils.writeNBytes(dos, photo);
            Utils.writeNBytes(dos, machinereadable);
            dos.write(identityCoreEn.toByteArray());
            dos.write(identityCore.toByteArray());
            dos.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return baos.toByteArray();
    }

    public IdentityData parse(byte[] buf) throws IOException {
        ByteArrayInputStream bain = new ByteArrayInputStream(buf);
        DataInputStream dis = new DataInputStream(bain);

        parseDIS(dis);

        dis.close();
        bain.close();
        return this;
    }

    public IdentityData parseDIS(DataInputStream dis) throws IOException {
        super.parseDIS(dis);

        code = Utils.readNBytesString(dis);
        identificationnumber = Utils.readNBytesString(dis);
        signatureofholder = Utils.readNBytes(dis);
        photo = Utils.readNBytes(dis);
        machinereadable = Utils.readNBytes(dis);
        identityCoreEn = new IdentityCore().parseDIS(dis);
        identityCore = new IdentityCore().parseDIS(dis);
        dis.close();

        return this;
    }

    /*
     * This is unique token name for a identity using Hash
     * Only pro country
     */
    public String uniqueNameIdentity() {

        try {
            if (identificationnumber == null)
                identificationnumber = "";
            return Base58.encode(Utils.sha256hash160(identificationnumber.trim().getBytes("UTF-8")));
        } catch (UnsupportedEncodingException e) {
            return "";
        }

    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getIdentificationnumber() {
        return identificationnumber;
    }

    public void setIdentificationnumber(String identificationnumber) {
        this.identificationnumber = identificationnumber;
    }

    public byte[] getSignatureofholder() {
        return signatureofholder;
    }

    public void setSignatureofholder(byte[] signatureofholder) {
        this.signatureofholder = signatureofholder;
    }

    public byte[] getPhoto() {
        return photo;
    }

    public void setPhoto(byte[] photo) {
        this.photo = photo;
    }

    public byte[] getMachinereadable() {
        return machinereadable;
    }

    public void setMachinereadable(byte[] machinereadable) {
        this.machinereadable = machinereadable;
    }

    public IdentityCore getIdentityCoreEn() {
        return identityCoreEn;
    }

    public void setIdentityCoreEn(IdentityCore identityCoreEn) {
        this.identityCoreEn = identityCoreEn;
    }

    public IdentityCore getIdentityCore() {
        return identityCore;
    }

    public void setIdentityCore(IdentityCore identityCore) {
        this.identityCore = identityCore;
    }
}
